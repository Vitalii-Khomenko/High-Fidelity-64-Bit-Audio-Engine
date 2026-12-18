# Local changes to dr_libs

`dr_flac.h`, `dr_mp3.h` and `dr_wav.h` are David Reid's single-file decoders
(public domain / MIT-0, https://github.com/mackron/dr_libs). Every change made
here is marked `HiFi Player:` in the source and listed below. Re-apply them
when updating a library.

## dr_flac v0.13.3

- `drflac__decode_flac_frame…` error paths: a decode error clears
  `pcmFramesRemaining`, so no samples of a frame without sample pointers are
  read (NULL read found by fuzzing).
- `drflac__seek_to_next_flac_frame`: a frame skipped half-way leaves no samples
  to read.
- `drflac__seek_to_pcm_frame__binary_search`: a corrupt first frame numbered past
  the target starts the search at `byteRangeLo` (an unsigned wrap became a
  negative float cast to unsigned, undefined behaviour).
- Same search: the compression ratio and the seek advance are clamped before the
  casts (`pcmRangeLo == 0` gave infinity).
- `drflac_seek_to_pcm_frame`: only a frame whose samples are still decoded is
  rewound in place.
- PICTURE metadata: the MIME type and description lengths are checked against
  the block before allocating (a file could ask for 4 GiB, and `length + 1`
  could wrap to 0; found by CodeQL, reachable only with a metadata callback,
  which this app does not pass).

## dr_mp3 v0.7.4

- `drmp3_init_internal`: the Xing frame count times the frames per MP3 frame
  is computed in 64 bits (the 32-bit product wrapped; found by CodeQL).

## dr_wav v0.14.5

- No changes. (The 2^64-byte chunk hang was fixed in `FileSource::seek`.)
