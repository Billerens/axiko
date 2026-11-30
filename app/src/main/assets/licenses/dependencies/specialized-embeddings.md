# Optional semantic models

The model files are downloaded when selected in Settings. The catalog pins each quantized ONNX export and tokenizer. EmbeddingGemma 2 uses the existing LiteRT-LM model package.

| Model | Upstream sources and license |
| --- | --- |
| EmbeddingGemma 2 Text 270M | [Model](https://huggingface.co/google/embeddinggemma-2), [LiteRT-LM package](https://huggingface.co/litert-community/embeddinggemma-2-text-270m-litert-lm), Apache 2.0 |
| Multilingual E5 Small | [Model](https://huggingface.co/intfloat/multilingual-e5-small), [ONNX export](https://huggingface.co/Xenova/multilingual-e5-small), MIT |
| Multilingual MiniLM L12 | [Model](https://huggingface.co/sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2), [ONNX export](https://huggingface.co/Xenova/paraphrase-multilingual-MiniLM-L12-v2), Apache 2.0 |
| BGE Small English 1.5 | [Model](https://huggingface.co/BAAI/bge-small-en-v1.5), [ONNX export](https://huggingface.co/Xenova/bge-small-en-v1.5), MIT |

The XLM-R tokenizer normalizer follows the documented [SentencePiece character map layout](https://github.com/huggingface/spm_precompiled/blob/master/src/lib.rs).
