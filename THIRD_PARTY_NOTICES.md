# Third-party notices and engineering references

## AMD FidelityFX Contrast Adaptive Sharpening (CAS)

SteadyCam Pro's GLES 3.0 fragment shader includes a port of the **sharpen-only, no-scaling** five-sample CAS kernel in `CinematicShaders.kt`.

- Upstream: https://github.com/GPUOpen-Effects/FidelityFX-CAS
- Reference implementation: `ffx-cas/ffx_cas.h`
- Copyright: Copyright (c) 2017-2020 Advanced Micro Devices, Inc.
- License: MIT. The complete license text follows.

Copyright (c) 2017-2020 Advanced Micro Devices, Inc. All rights reserved.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.

## Projects studied as engineering references

The following projects were reviewed for API patterns, architecture, and algorithms. Their source code has **not** been copied into SteadyCam Pro as part of this change unless separately identified above.

- Android Camera Samples: https://github.com/android/camera-samples (Apache-2.0). Reference for Camera2 constrained high-speed sessions, CameraX video stabilization, HDR, RAW capture, and runtime capability checks.
- LineageOS Aperture: https://github.com/LineageOS/android_packages_apps_Aperture (Apache-2.0 for the reviewed camera app files). Reference for camera mode, quality, and video stabilization capability handling.
- Grafika: https://github.com/google/grafika (Apache-2.0). Reference for EGL surfaces, SurfaceTexture-to-encoder flow, timestamp handling, and encoder draining.
- FidelityFX FSR: https://github.com/GPUOpen-Effects/FidelityFX-FSR (MIT). Reviewed as an optional spatial upscaling path; not integrated.
- Gyroflow: https://github.com/gyroflow/gyroflow (GPL-3.0). Studied for timestamped gyro integration, orientation smoothing, adaptive zoom, and rolling-shutter concepts. No Gyroflow source code is copied into this project.
- HDR+: https://github.com/timothybrooks/hdr-plus (MIT). Studied for RAW burst alignment/merge concepts. No HDR+ source code is copied into this project.
- Real-ESRGAN ncnn Vulkan: https://github.com/xinntao/Real-ESRGAN-ncnn-vulkan (MIT). Evaluated as a possible offline photo-enhancement backend; no source or model weights are included.
- NAFNet: https://github.com/megvii-research/NAFNet (MIT for the reviewed repository license). Evaluated as a possible offline restoration backend; no source or model weights are included.
- SwinIR: https://github.com/JingyunLiang/SwinIR (Apache-2.0). Evaluated as a possible offline restoration backend; no source or model weights are included.

Open Camera is GPL-3.0-or-later: https://opencamera.sourceforge.io/. It was reviewed for feature behaviour only. Its source code is not copied into SteadyCam Pro.
