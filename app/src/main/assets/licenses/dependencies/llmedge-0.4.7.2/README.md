# LLMEdge 0.4.7.2 image runtime

Axiko uses the Android image worker in LLMEdge to run local text-to-image models.
The packaged `libsdcpp.so` includes stable-diffusion.cpp and its GGML fork. The
`libomp.so` binary is OpenMP from Android NDK r27c.

| Component | Source | Terms |
| --- | --- | --- |
| LLMEdge 0.4.7.2 | [Tag V0.4.7.2](https://github.com/Aatricks/llmedge/tree/V0.4.7.2) | [Apache 2.0](LICENSE.txt) |
| stable-diffusion.cpp | [Fork revision bbcef27](https://github.com/Aatricks/stable-diffusion.cpp/tree/bbcef27c6bd395252ba601ae9498ed6e6f6b1ed7) | [MIT](stable-diffusion.cpp-LICENSE.txt) |
| GGML | [Fork revision 0ce7ad3](https://github.com/leejet/ggml/tree/0ce7ad348a3151e1da9f65d962044546bcaad421) | [MIT](ggml-LICENSE.txt) |
| LLVM OpenMP | [Android NDK r27c](https://github.com/android/ndk/wiki/Changelog-r27) | [Apache 2.0 with LLVM exceptions](OpenMP-LICENSE.txt) |

Model weights are downloaded separately from their publishers. SD-Turbo is powered by Stability AI.
See the [Stability AI Community License](https://stability.ai/license) and
[original SD-Turbo model card](https://huggingface.co/stabilityai/sd-turbo). The
[GGUF conversion](https://huggingface.co/samoudi/sd-turbo-gguf) identifies the source checkpoint.

Bonsai Image 4B uses the [Apache 2.0 transformer](https://huggingface.co/prism-ml/bonsai-image-ternary-4B-unpacked),
[LLMEdge author's GGUF](https://huggingface.co/Aatricks/bonsai-image-ternary-4B-FLUX2-klein-GGUF),
[Qwen3-4B](https://huggingface.co/Qwen/Qwen3-4B) and the
[FLUX.2 Klein 4B autoencoder export](https://huggingface.co/Comfy-Org/Flux-2-Klein-4B).
