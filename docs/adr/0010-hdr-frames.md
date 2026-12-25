# 0010. Frames of HDR videos: read by Clipra's own decoder where the system's retriever can't

- Status: Accepted
- Date: 2026-12-25
- Issues: #495
- Amends: point 5 of [0009](0009-hdr-to-sdr.md), which left masks, camera motion and face tracking to the system's retriever, whatever the video.

## Context
Cutout, Stabilize and Follow face look at every frame of a video, or at a clip's stretch of it, and Auto-reframe through them. They read the proxy when there is one, else the original, with `MediaMetadataRetriever`. 0009 kept that for HDR videos, because these tools look for shapes, not colours. But the retriever doesn't give the frames:

- **HDR.** On an Android 17 emulator it gives the first 12 to 16 frames of an HLG or PQ video and then none (`FrameDecoder: Received error -11 (WOULD_BLOCK)`). On Android 10 it gives them all.
- **Dolby Vision.** It takes the file's first video track, and an app can't tell it another. From Android 11 on that is Dolby Vision's, so a phone without a decoder for it gets no frame, not even of a file whose base layer is SDR.

So the tools failed on every HDR video without a proxy: for good at 720p or less, and until the proxy is made above that.

## Decision
- **The rule** is whether the retriever reads the file as Clipra does (`MediaExtractor.retrieverReads`, beside `videoTrack()`): the first video track is the one Clipra takes, and it is not HDR. It is the same on every Android version, so there is one path to test.
- **One reader for the three tools** (`FrameReader`) goes by it. A file the retriever reads is left to it, as before: every SDR video and every proxy. Any other is decoded by `VideoFrameSource`, drawn by `VideoFrameDrawer` and read back, with one decoder and one GL context for the whole file, on the thread that asks.
- **The pictures have the proxy's size** (`ProxyGenerator.size`). The tools see the same before and after the proxy is made, and a batch of 4K frames doesn't sit in memory.
- **A frame's index comes from its time**, never from counting, since a decoder starts at a key frame and can leave frames out. No frame at all is a failure.
- **Stills go by the same rule** (`Thumbnails`), where 0009 asked only whether the file is HDR. A Dolby Vision video over SDR gets its thumbnail and filmstrip.

### Rejected
- **A proxy for every HDR video, and the tools wait for it.** Everyone who asks would have to wait, a person on Follow face and the export too, and a proxy that can't be made would never come. It is slower as well: with a draft of this reader on the Android 17 emulator, a 3 s HLG clip in 1080p was steadied from the original in 2.8 s, where making its proxy took 4.7 s and steadying from that 1.5 s. And small HDR clips would play from an encoded copy.
- **A new retriever for each batch of frames.** It starts at the key frame again and stops at the same frame.
- **SDR videos through the new reader too.** One path instead of two, but it changes what works today on every phone.

## Consequences
- The tools find much the same in an HDR original as in its proxy. Measured with that draft for a 1080p clip, against the same clip in SDR: the camera's path was 1.0 px of 720 off from either, and the face 2.1 % of the frame from the original and 2.0 % from the proxy.
- The tools now hold a decoder and a GL context of the app's own while they read such a file, where the retriever's decoder is the system's.
- CI only compiles the tests that read real videos (`HdrAnalysisTest`, `FaceTracksTest`). They have to be run on Android 17: Android 10's retriever reads HDR videos to the end, so there they pass without this decision too.
- **Not known:** whether a real phone's retriever stops as well, Android 11 to 16, and 10-bit files, which the emulators can't decode.
- **To watch:** the time a phone takes to read a 4K HDR original. If that is much more than making the proxy takes, waiting for the proxy is the better way after all.
