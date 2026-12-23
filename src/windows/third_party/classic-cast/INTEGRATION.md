# Classic Chromecast caster integration

Source: https://github.com/RikvdReijen/classic-chromecast-caster
Revision: `6cd9fdd1c7b1ca7d88f1023eff4f13a3032c5bab`
License: Apache-2.0. See `LICENSE` and `NOTICE` in this directory.

Mesh vendors the protocol and media libraries, not the upstream application.
Modified files carry notices in their headers. Mesh adds receiver acknowledgement
and audio setup errors to the session status, stops a launched receiver if setup
fails, and keeps the protocol project compatible with the .NET 8 compiler used
by Mesh. The media project uses NAudio 2.4.0 to match Mesh.App; its audio buffer
constructor was updated for that version.
The video capture wait is 5 ms, and the raw-frame encoder queue replaces stale
captures instead of accumulating them. Encoded H.264 frames are not dropped.

FFmpeg is invoked as an external executable for H.264 encoding. It is not included
in this source tree or the application output. Put `ffmpeg.exe` next to Mesh.App.exe
or install it on the Windows PATH. Distribution of an FFmpeg binary requires a
separate license review.
