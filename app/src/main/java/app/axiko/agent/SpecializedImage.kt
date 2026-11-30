package app.axiko.agent

import android.graphics.Bitmap
import app.axiko.App
import io.aatricks.llmedge.DiffusionWorkerMode
import io.aatricks.llmedge.ImageRuntimeConfig
import io.aatricks.llmedge.LLMEdge
import io.aatricks.llmedge.LLMEdgeConfig
import io.aatricks.llmedge.image.ImageGenerationRequest
import io.aatricks.llmedge.model.ModelSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/** Runs installed diffusion weights in the SDK's separate Android process. */
internal object SpecializedImage {
    private const val SD_TURBO = "sd-turbo-q4"
    private const val BONSAI = "bonsai-image-4b"
    private val config = LLMEdgeConfig(image = ImageRuntimeConfig(workerMode = DiffusionWorkerMode.ISOLATED_PROCESS))

    fun generate(id: String, directory: File, args: JSONObject, cancelled: () -> Boolean): ByteArray {
        require(id == SD_TURBO || id == BONSAI) { "Unknown local image model." }
        val bonsai = id == BONSAI
        val prompt = args.optString("prompt").trim()
        val negative = args.optString("negativePrompt").trim()
        val width = args.optInt("width", 512)
        val height = args.optInt("height", 512)
        val steps = args.optInt("steps", 4)
        val maxSide = if (bonsai) 768 else 512
        val maxSteps = if (bonsai) 8 else 4
        require(prompt.length in 1..4000 && negative.length <= 4000) { "Enter an image prompt of up to 4000 characters." }
        require(width in 256..maxSide && height in 256..maxSide && width % 64 == 0 && height % 64 == 0) {
            "This model supports image dimensions of 256–$maxSide pixels, in multiples of 64."
        }
        require(steps in 1..maxSteps) { "This model supports 1–$maxSteps steps." }
        val seed = args.optLong("seed", -1)
        require(seed == -1L || seed in 0..0xffff_ffffL) { "Use a seed between 0 and 4294967295, or -1 for a random seed." }
        val request = ImageGenerationRequest(
            prompt = prompt,
            negative = negative,
            width = width,
            height = height,
            steps = steps,
            cfgScale = 1f,
            seed = seed,
            model = local(directory, if (bonsai) "bonsai-flux2-klein-ternary-q2_k.gguf" else "sd_turbo_q4_0.gguf"),
            vae = if (bonsai) local(directory, "flux2-vae.safetensors") else null,
            textEncoder = if (bonsai) local(directory, "Qwen_3_4b-Q3_K_M.gguf") else null,
            splitDiffusionModel = bonsai,
            sequential = bonsai,
        )
        check(!cancelled()) { "Image generation cancelled." }
        return runBlocking {
            LLMEdge.create(App.instance, this, config).use { edge ->
                val image = edge.image
                val generation = async { image.generate(request) }
                val monitor = launch {
                    while (!generation.isCompleted) {
                        if (cancelled()) {
                            image.cancelGeneration()
                            generation.cancel(CancellationException("Image generation cancelled."))
                            break
                        }
                        delay(150)
                    }
                }
                try {
                    val bitmap = generation.await()
                    try {
                        check(!cancelled()) { "Image generation cancelled." }
                        ByteArrayOutputStream().use { output ->
                            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "Cannot encode the image." }
                            output.toByteArray()
                        }
                    } finally {
                        bitmap.recycle()
                    }
                } finally {
                    monitor.cancel()
                }
            }
        }
    }

    private fun local(directory: File, name: String): ModelSpec {
        val file = File(directory, name)
        require(file.isFile && file.length() > 0) { "Missing image model file: $name" }
        return ModelSpec.localFile(file)
    }
}
