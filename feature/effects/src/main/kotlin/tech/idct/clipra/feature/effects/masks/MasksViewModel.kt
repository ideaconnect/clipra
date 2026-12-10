package tech.idct.clipra.feature.effects.masks

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import tech.idct.clipra.core.data.di.ApplicationScope
import tech.idct.clipra.core.data.project.OpenProjects
import tech.idct.clipra.core.data.project.ProjectSession
import tech.idct.clipra.core.engine.media.MediaCache
import tech.idct.clipra.core.model.Clip
import tech.idct.clipra.core.model.FaceBox
import tech.idct.clipra.core.model.Filters
import tech.idct.clipra.core.model.Mask
import tech.idct.clipra.core.model.MaskShape
import tech.idct.clipra.core.model.Project
import tech.idct.clipra.core.model.edit.FollowFace
import tech.idct.clipra.core.model.edit.KeyframeTarget
import tech.idct.clipra.core.model.edit.SetEffectParam
import tech.idct.clipra.core.model.edit.SetEffectStrength
import tech.idct.clipra.core.model.edit.SetMask
import tech.idct.clipra.core.model.edit.ToggleKeyframe
import tech.idct.clipra.core.model.filter
import tech.idct.clipra.core.model.maskAt
import javax.inject.Inject

/** What the Masks screen shows: the clip and its mask. */
data class MasksUiState(
    val project: Project? = null,
    val clip: Clip? = null,
    val loaded: Boolean = false,
    /** Where the editor's playhead was: the mask shown and edited is the one at this moment. */
    val playheadUs: Long = 0,
    /** Follow face (#52) at work on the clip: how far along, 0 to 1; null when it isn't. */
    val tracking: Float? = null,
    /** How the clip's last Follow face ended without a path: no face, failed, or changed. */
    val note: FollowFaces.Note? = null,
) {
    /** The mask at the playhead, its keyframes applied (#21). */
    val mask: Mask?
        get() = clip?.let { it.maskAt(playheadUs - it.startUs) }

    /** The effect the mask limits: the one it names, else the clip's filter, else Mosaic. */
    val effectType: String
        get() = clip?.mask?.effect ?: clip?.filter?.type ?: DEFAULT_EFFECT

    companion object {
        /** A mask on a clip without effects starts by hiding a region in Mosaic. */
        const val DEFAULT_EFFECT = "mosaic"
    }
}

@HiltViewModel
class MasksViewModel @Inject constructor(
    private val projects: OpenProjects,
    private val followFaces: FollowFaces,
    val mediaCache: MediaCache,
    @param:ApplicationScope private val appScope: CoroutineScope,
    savedState: SavedStateHandle,
) : ViewModel() {
    private val projectId: String? = savedState["projectId"]
    private val clipId: String? = savedState["clipId"]

    /** Where the editor's playhead was; the preview shows this moment. */
    val playheadUs: Long = savedState["playheadUs"] ?: 0L

    private var session: ProjectSession? = null
    private val mutableState = MutableStateFlow(MasksUiState(playheadUs = playheadUs))

    val state: StateFlow<MasksUiState> = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            val opened = projectId?.let { projects.acquire(it) }
            session = opened
            if (opened == null) {
                mutableState.update { it.copy(loaded = true) }
                return@launch
            }
            // The clip's Follow face goes on in the background (#336): coming back shows it.
            val key = clipId?.let { FollowFaces.Key(opened.project.id, it) }
            combine(opened.state, followFaces.statuses) { session, statuses ->
                session to key?.let { statuses[it] }
            }.collect { (session, follow) ->
                mutableState.update {
                    it.copy(
                        project = session.project,
                        clip = clipId?.let { id -> session.project.findClip(id)?.second },
                        loaded = true,
                        tracking = follow?.progress,
                        note = follow?.note,
                    )
                }
            }
        }
    }

    /** Picks the shape; None takes the mask away. The first shape adds the effect if needed. */
    fun shape(shape: MaskShape) {
        val clip = state.value.clip ?: return
        if (shape == MaskShape.None) {
            session?.edit(SetMask(clip.id, null))
            return
        }
        val mask = (state.value.mask ?: Mask(feather = DEFAULT_FEATHER)).copy(shape = shape)
        val type = state.value.effectType
        session?.edit(
            SetMask(clip.id, mask.copy(effect = type), addIfMissing = type, atUs = playheadUs),
        )
    }

    /** Commits a change to the mask (a drag, a slider, Invert, Applies to). */
    fun setMask(mask: Mask) {
        val clip = state.value.clip ?: return
        session?.edit(SetMask(clip.id, mask, addIfMissing = mask.effect, atUs = playheadUs))
    }

    /** Adds a mask keyframe at the playhead, or deletes the one there (#21). */
    fun toggleKeyframe() {
        val clip = state.value.clip ?: return
        session?.edit(ToggleKeyframe(clip.id, playheadUs, KeyframeTarget.Mask))
    }

    /**
     * Follow face (#52): finds the face along the clip (with progress) and makes the mask follow
     * it as keyframes, in one step; off stops following, leaving the mask where it is. The search
     * goes on in the background while the project is open ([FollowFaces], #336).
     */
    fun followFace(on: Boolean) {
        val clip = state.value.clip ?: return
        val session = session ?: return
        if (!on) {
            followFaces.stop(session.project.id, clip.id)
            // The session's clip, not the screen's: a path applied just before the stop is
            // there first.
            if (session.project.findClip(clip.id)?.second?.mask?.followFace == true) {
                session.edit(FollowFace(clip.id, null, atUs = playheadUs))
            }
            return
        }
        // The face under the mask, as it is at the playhead.
        val atUs = (playheadUs - clip.startUs).coerceIn(0, clip.durationUs)
        val near = clip.maskAt(atUs)?.takeIf { it.shape != MaskShape.None }?.let {
            FaceBox(it.x, it.y, it.width, it.height)
        }
        followFaces.start(session, clip.id, atUs, near, effect = state.value.effectType)
    }

    fun setBlockSize(size: Float) {
        val clip = state.value.clip ?: return
        if (clip.effects.none { it.type == "mosaic" }) return
        session?.edit(SetEffectParam(clip.id, "mosaic", Filters.MOSAIC_SIZE, size))
    }

    /** Sets the strength of the clip's effect [type], the one the mask limits (#239). */
    fun setStrength(type: String, strength: Float) {
        val clip = state.value.clip ?: return
        val index = clip.effects.indexOfFirst { it.type == type }
        if (index < 0) return
        session?.edit(SetEffectStrength(clip.id, index, strength))
    }

    override fun onCleared() {
        if (session != null && projectId != null) appScope.launch { projects.release(projectId) }
    }

    private companion object {
        const val DEFAULT_FEATHER = 0.04f
    }
}
