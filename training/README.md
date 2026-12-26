# Training

The scripts that made `engine/src/main/cpp/colour_model.h` and `upscale_model.h`. They need numpy, scipy, Pillow, jax, optax and ffmpeg, and the photos in `/tmp/train`:

- CC0: Ashim D'Silva, Canazei Granite Ridges, Mr. Lee, Photo by SpaceX and Sunset by the Pier, from elementary/wallpapers
- Public domain or CC0 test pictures from scikit-image: astronaut, chelsea, coffee, rocket

Run `upscale.py`, then `colour.py`, then `upscale_quantise.py`. Results on photos left out of the training: the upscaler gains 0.68 dB over Catmull-Rom scaling after conversion to 8 bits, and each colour output is limited to the share that beat doing nothing.
