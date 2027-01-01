# Adaptive energy engine

## Live mode priority

When battery is at least 30%, or the phone is charging:

1. CPU decoding + GPU/NPU enhancement when compatible and capable of smooth playback.
2. Android video decoder + full GPU enhancement.
3. Android video decoder + light GPU colour processing.
4. Android video decoder direct to surface.

CPU-only decoding is an additional compatibility fallback when needed. HDR, protected media, unsupported formats, thermal limits and renderer failures override quality preference. Android's decoder may itself use software when no hardware codec is available.

Below 30%, the planner uses a battery-weighted objective. For finite movies it can reduce extras when estimated remaining playback exceeds the available charge. It returns through lean mode as conditions improve, or disables finish-on-battery protection on charging / reaching 30%. Battery protection is not a permanent decoder failure.

The controller checks the actual running mode during playback. It uses codec-specific decoding cost/compatibility estimates, resolution, frame rate, thermal state and measured frame drops. GPU work can reduce immediately and upgrades wait at least 30 seconds after a previous requested level change. Decoder changes are rate limited; the normal interval is five minutes, with shorter 30-second hot/battery fallback and 90-second quality recovery windows. A real decode failure still uses the existing safety fallback. Changing decoders can cause a short interruption.

## Measurements and limits

Direct, light and full chip modes and each CPU plan have independent power and frame timing models. Steady windows are sampled while unplugged, including battery-saving playback. Windows reset on mode, display brightness, thermal state, codec/bitrate bucket and other playback-context changes. Startup, seeking, paused playback, auto captions and picture-in-picture are excluded. Current is interpreted using Android BatteryManager's microampere units; a trimmed estimate rejects inconsistent samples, with a charge-counter cross-check when the counter has sufficient resolution.

These are whole-device drain estimates, not measured per-app energy. Background activity and display content can still affect readings. Previous learned model data is intentionally reset because it combined chip modes. The live figures and logs report mode, estimated device current, frame-drop share and learned sample counts. Validate on real devices with repeated runs of the same file, fixed brightness/volume, identical network conditions and temperature, and no unrelated foreground apps. Compare mAh per playback hour, frame drops, and switching interruptions; do not claim measured battery savings until this comparison is performed.

## Deployment

Normal AIDX updates still use the manual shared updater. Development deployments can be managed in McpAdbAndroidLogger with a per-app release channel; this requires the updated logger, local authorization and compatible release metadata.
