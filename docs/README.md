# libinfinisound documentation index

Reusable audio parsing, decoding, synthesis, metadata, playlists, and signal processing.

## Start here

- [Project overview and standalone build](../README.md).
- [Repository-specific agent guidance](../AGENTS.md).
- [InfiniForge ecosystem map](ECOSYSTEM.md) — generated from the organization manifest; do not edit this copy.

## API, architecture, and implementation documentation

- [README.md](../README.md) — public API overview, build instructions, and supported boundary.
- [CAPABILITIES.md](../CAPABILITIES.md) — runtime capability registration and discovery contract.
- [architecture.md](architecture.md) — API, architecture, or behavior details.
- [third-party.md](third-party.md) — API, architecture, or behavior details.
- [SOURCE_PROVENANCE.md](../SOURCE_PROVENANCE.md) — source history, provenance, license, and attribution records.

## Additional component documentation

- [Portability roadmap](portability-roadmap.md).
- [Validation of portable/native decoding](validation.md).

- [PCM effects](pcm-effects.md): immutable selection processing, filters, gate and normalization.

- [CD audio preparation, progressive playback and byte budgets](architecture.md#cd-audio-preparation).

- [CD streaming, exact timeline headers and Android file projection](architecture.md#cd-streaming-and-android-file-projection).
- [Tempo and transient estimation](tempo-estimation.md): optional estimate and event contract for visual-reactive hosts.

`audio-core` exposes `com.infinifolder.audio.encode.CdAudioEncoder` for streaming signed 16-bit little-endian stereo CD PCM at 44.1 kHz to FLAC or 320-kbit/s MP3. FLAC uses constant, fixed-order-2/Rice or verbatim subframes per RFC 9639 and preserves PCM MD5; MP3 uses pinned Jump3r 1.0.5 public APIs with a delay/padding tag. Inputs are borrowed; output files are caller-owned and removed on failure.
- [LICENSE.md](../LICENSE.md).
