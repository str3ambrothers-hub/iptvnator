# Playing .mkv on iPhone without VLC / FFmpeg (design, not built)

Status: BUILT 2026-12-21, in C (`Sources/Mkv/mkvhls.c`) instead of Swift so it can be tested on Linux; see STREAMBROS.md. The text below is the original design. Owner chose this route over VLC's
library because of licensing (VLC's library is LGPL; the owner wants no libVLC/FFmpeg in the apps).

## Why
Apple's player (AVPlayer) cannot open a Matroska (`.mkv`) file. It can decode what is usually inside:
H.264 / H.265 video and AAC / AC-3 / E-AC-3 audio. So the plan is to unwrap (demux) the file ourselves and
hand the pieces to AVPlayer in a form it accepts: fragmented MP4 (fMP4) segments listed in an HLS playlist.
No decoding is done by us, so no codec library is needed. Writing a Matroska reader and an fMP4 writer in Swift
is our own code (no third-party licence).

## Pipeline (all on the phone)
1. `MkvSource`: reads the file over HTTP with Range requests (the provider must answer 206; to be tested).
2. `MatroskaReader`: parses EBML: Segment > Info (duration, timescale), Tracks (codec id, codec private,
   channels, sample rate, language, default flag), Cues (seek index), Clusters > SimpleBlock / BlockGroup.
   It reads the header and Cues first (a few hundred KB), then clusters on demand.
3. `FragmentWriter`: turns blocks into fMP4: an init segment (`ftyp` + `moov` with `avcC` / `hvcC` from the
   track's codec private data, `esds` for AAC, `dac3` / `dec3` for AC-3 / E-AC-3) and a `moof` + `mdat` per ~6 s group
   that starts at a keyframe. H.264/H.265 data in Matroska is length-prefixed already (same as MP4).
4. `LocalHls`: the existing local server (127.0.0.1) serves `/hls/<id>/index.m3u8`, `/init.mp4`, `/seg-N.m4s`.
   The playlist is VOD with the full duration from Matroska Info, so AVPlayer shows a normal seek bar.
   Seeking jumps to the nearest Cue, and segments are produced from there.
5. AVPlayer plays that URL. Resume, picture-in-picture, AirPlay and the lock-screen controls come from AVPlayer.

## What will not play (be honest in the app)
- Audio DTS, DTS-HD, TrueHD (common in some rips): AVPlayer cannot decode them. Options: play with no sound
  and say so, or pick another audio track if the file has one. Never silently fail.
- Video MPEG-2 / VC-1 / XviD in `.avi`: not supported by AVPlayer either.
- Subtitles: SRT / ASS text tracks can be shown by the web layer; image subtitles (PGS) are not planned.
- Dolby Vision / HDR10 metadata passes through only if the init segment carries it; first version targets SDR.
These depend on the owner's provider files. The first real test is the owner's tester playing one movie and one
episode; the codec screenshots (VLC > Tools > Codec Information) would settle it before building.

## Risks
- Providers that do not support Range requests: fall back to sequential reading from the start; seeking then re-reads.
- Large `moov`-less live-style MKVs without Cues: build an index while reading (slower first seek).
- Audio/video sync after seeking, B-frame timestamps (composition offsets in `trun`): needs tests with real files.
- iOS may suspend the local server when the app is backgrounded; AVPlayer background audio needs the audio
  background mode. Test with the screen locked.

## Test plan
- Write the Matroska reader and fMP4 writer as plain Swift with no UI so they run in XCTest on the Mac runner
  with small synthetic `.mkv` fixtures generated in the test (no real provider content in the repo).
- Check the produced segments with `mp4dump`-style assertions (box layout) in CI; real playback is checked by the tester.

## Order of work
1. Matroska reader + tests (header, Tracks, Cues, Cluster blocks, lacing).
2. fMP4 writer + tests (init segment, one fragment).
3. Local HLS endpoints + AVPlayer hookup + resume.
4. Seeking, audio-track choice, error messages.
