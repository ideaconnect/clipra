package tech.idct.clipra.feature.effects.masks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tech.idct.clipra.core.data.project.ProjectSession
import tech.idct.clipra.core.engine.media.FaceFinder
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.FaceBox
import tech.idct.clipra.core.model.FaceTracking
import tech.idct.clipra.core.model.MediaAsset
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.edit.EditCommand
import tech.idct.clipra.core.model.edit.EditRejected
import tech.idct.clipra.core.model.edit.FollowFace
import tech.idct.clipra.core.model.mediaTimeAt
import java.util.Collections
import java.util.WeakHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Follow face (#52) in the background (#336): each clip's search runs in the work of its open
 * project ([ProjectSession.work]), so it goes on when the Masks screen closes or another clip is
 * picked, and stops when the project closes. Each clip has its own progress and its own note.
 * Clips of one media take turns (the one waiting is at 0 %); clips of other media search at the
 * same time. The path found becomes one [FollowFace] edit in the project's history, whichever
 * screen is open, but only while the clip still plays the frames it was found in ([pathFits]).
 */
@Singleton
class FollowFaces @Inject constructor(private val finder: FaceFinder) {
    /** A clip of an open project. A duplicated project keeps its clip ids, so both are needed. */
    data class Key(val projectId: String, val clipId: String)

    /** Why a clip's last search ended without a path. */
    enum class Note {
        /** No face was found in the clip. */
        NoFace,

        /** The media could not be read, or the path could not be applied. */
        Failed,

        /** The clip changed while it was searched, so the path no longer fits it. */
        Changed,
    }

    /** A clip's search: how far along it is (0 to 1) while it works, else how it ended. */
    data class Status(val progress: Float? = null, val note: Note? = null)

    private val lock = Any()
    private val jobs = HashMap<Key, Job>()

    /** One search at a time per media of a project; a cancelled wait leaves the queue. */
    private val turns = HashMap<Pair<String, String>, Mutex>()

    /** The sessions whose end forgets their notes. */
    private val watched = Collections.newSetFromMap(WeakHashMap<ProjectSession, Boolean>())
    private val mutableStatuses = MutableStateFlow<Map<Key, Status>>(emptyMap())

    /** Every clip that searches or has a note, by project and clip. */
    val statuses: StateFlow<Map<Key, Status>> = mutableStatuses.asStateFlow()

    /** Whether clip [clipId] of project [projectId] is searched now (waiting for its turn too). */
    fun isTracking(projectId: String, clipId: String): Boolean =
        synchronized(lock) { Key(projectId, clipId) in jobs }

    /**
     * Starts the search for clip [clipId] of [session]'s project, unless it runs already: the
     * face nearest [near] at [atUs] (clip time; where the mask is), as the clip is now. The path
     * keeps the mask's look at [atUs] and adds [effect] if the clip lacks it ([FollowFace]).
     */
    fun start(
        session: ProjectSession,
        clipId: String,
        atUs: Long,
        near: FaceBox?,
        effect: String?,
    ) {
        val project = session.project
        val clip = project.findClip(clipId)?.second ?: return
        val asset = clip.source?.let { project.asset(it.mediaId) } ?: return
        val key = Key(project.id, clipId)
        synchronized(lock) {
            if (key in jobs || !session.work.isActive) return
            watch(session)
            mutableStatuses.update { it + (key to Status(progress = 0f)) }
            val job = session.work.launch(start = CoroutineStart.LAZY) {
                search(session, key, clip, asset, atUs, near, effect)
            }
            jobs[key] = job
            // Ended without a note (stopped by the project's close, or never run because the
            // project closed meanwhile): nothing is left to show.
            job.invokeOnCompletion {
                synchronized(lock) {
                    if (jobs[key] === job) {
                        jobs.remove(key)
                        mutableStatuses.update { it - key }
                    }
                }
            }
            job.start()
        }
    }

    /** Stops clip [clipId]'s search and forgets its note; the other clips go on as they are. */
    fun stop(projectId: String, clipId: String) {
        val key = Key(projectId, clipId)
        synchronized(lock) {
            jobs.remove(key)?.cancel()
            mutableStatuses.update { it - key }
        }
    }

    private suspend fun search(
        session: ProjectSession,
        key: Key,
        clip: Clip,
        asset: MediaAsset,
        atUs: Long,
        near: FaceBox?,
        effect: String?,
    ) {
        val self = currentCoroutineContext().job
        try {
            val samples = turn(key.projectId, asset.id).withLock {
                withContext(Dispatchers.Default) {
                    finder.find(
                        asset,
                        clip,
                        atUs,
                        near,
                        onProgress = { p -> report(key, self, Status(progress = p)) },
                        stopped = { !isActive },
                    )
                }
            }
            // Stopped meanwhile: nothing more to show or apply.
            currentCoroutineContext().ensureActive()
            if (samples == null) {
                end(key, self, Note.Failed)
                return
            }
            val path = FaceTracking.track(samples)
            if (path == null) {
                end(key, self, Note.NoFace)
                return
            }
            apply(session, key, self, FollowFaceIfItFits(clip, path, atUs, effect))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The media is gone or can't be decoded: the clip says so, the app goes on.
            end(key, self, Note.Failed)
        }
    }

    /** Applies the path, unless the search was stopped: then it never lands. */
    private fun apply(session: ProjectSession, key: Key, self: Job, edit: FollowFaceIfItFits) =
        synchronized(lock) {
            if (jobs[key] !== self || !self.isActive) return@synchronized
            val rejected = session.edit(edit)
            val note = when {
                // The clip was deleted: there is nothing to say anything about.
                rejected?.reason == EditRejected.Reason.ClipNotFound -> null

                rejected != null -> Note.Failed

                edit.changed -> Note.Changed

                else -> null
            }
            end(key, self, note)
        }

    private fun report(key: Key, self: Job, status: Status) = synchronized(lock) {
        if (jobs[key] === self) mutableStatuses.update { it + (key to status) }
    }

    /** The search of [key] ended: its note, or nothing when it has none. */
    private fun end(key: Key, self: Job, note: Note?) = synchronized(lock) {
        if (jobs[key] !== self) return@synchronized
        jobs.remove(key)
        mutableStatuses.update { if (note == null) it - key else it + (key to Status(note = note)) }
    }

    private fun turn(projectId: String, mediaId: String): Mutex =
        synchronized(lock) { turns.getOrPut(projectId to mediaId) { Mutex() } }

    /** When [session] closes (its work has ended), every note of its project is forgotten. */
    private fun watch(session: ProjectSession) {
        if (!watched.add(session)) return
        val projectId = session.project.id
        session.work.coroutineContext.job.invokeOnCompletion {
            synchronized(lock) {
                jobs.keys.removeAll { it.projectId == projectId }
                turns.keys.removeAll { it.first == projectId }
                mutableStatuses.update { all -> all.filterKeys { it.projectId != projectId } }
            }
        }
    }

    /**
     * [FollowFace] with the path found for [started] (the clip as it was when the search began),
     * applied to the clip as it is now only when the path still fits it ([pathFits]); else the
     * project stays as it is and [changed] says why. In the session's history, so the check and
     * the edit see the same project.
     */
    private class FollowFaceIfItFits(
        private val started: Clip,
        private val path: List<Pair<Long, FaceBox>>,
        private val atUs: Long,
        private val effect: String?,
    ) : EditCommand {
        var changed = false
            private set

        override fun apply(project: Project): Project {
            val now = project.findClip(started.id)?.second
                ?: throw EditRejected(EditRejected.Reason.ClipNotFound)
            if (!pathFits(started, now)) {
                changed = true
                return project
            }
            // The mask keeps its look from the same moment of the clip, wherever it moved (R1).
            return FollowFace(now.id, path, now.startUs + atUs, effect).apply(project)
        }
    }

    companion object {
        /**
         * Whether a path found for [started] fits the clip as it is [now]: the same media, the
         * same stabilization (the boxes are moved by it), and at each sample time the same media
         * time as before, for as long as the clip now lasts. A moved clip or one cut shorter at
         * its end keeps its path (the keyframes past its end wait there should it grow again);
         * one cut at its start, sped up, slowed down or reversed shows other frames at those
         * times, and doesn't.
         */
        fun pathFits(started: Clip, now: Clip): Boolean {
            if (now.source?.mediaId != started.source?.mediaId) return false
            if (now.stabilize != started.stabilize) return false
            val before = mediaTimes(started)
            val after = mediaTimes(now)
            return after.size <= before.size && after == before.subList(0, after.size)
        }

        /** The media time at each of Follow face's samples along [clip]. */
        private fun mediaTimes(clip: Clip): List<Long?> =
            (0 until clip.durationUs step FaceTracking.SAMPLE_US).map { clip.mediaTimeAt(it) }
    }
}
