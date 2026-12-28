# Training

The scripts that made `engine/src/main/cpp/colour_model.h` and `upscale_model.h`. They need numpy, scipy, Pillow, jax, optax and ffmpeg, and the photos in `/tmp/train`:

- CC0: Ashim D'Silva, Canazei Granite Ridges, Mr. Lee, Photo by SpaceX and Sunset by the Pier, from elementary/wallpapers
- Public domain or CC0 test pictures from scikit-image: astronaut, chelsea, coffee, rocket

Run `upscale.py`, then `colour.py`, then `upscale_quantise.py`. Results on photos left out of the training: the upscaler gains 0.68 dB over Catmull-Rom scaling after conversion to 8 bits, and each colour output is limited to the share that beat doing nothing.

`clean.py` stands alone. It damages the photos with H.264, H.265, MPEG-4, MPEG-2 and VP9 at four qualities each and learns which strength of the shader's clean-up comes closest to the original. On photos left out of the training it gains 0.09 dB, twice as much as the best fixed strength; the best possible with this filter is 0.2 dB. That is little to see by itself; its main use is to keep sharpening away from the damage.
- `voice_export.py`: writes the published weights of GTCRN as `engine/src/main/cpp/voice_model.h`
