package com.example.minosskytracker.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import com.example.minosskytracker.sky.DetectionProfile
import com.example.minosskytracker.sky.SkyObservationPolicy
import java.nio.FloatBuffer
import java.util.Locale

/**
 * On-device YOLOv8n detector backed by ONNX Runtime for Android.
 * The model is loaded from assets and runs entirely on the phone CPU.
 * Only the dedicated AI executor should call [load], [detect] and [close].
 */
class YoloV8Detector(
    private val context: Context,
    private val modelAsset: String = "yolov8n.onnx",
    val inputSize: Int = 640,
    private val confidenceThreshold: Float = 0.35f,
    private val iouThreshold: Float = 0.45f,
    private val numThreads: Int = 4
) {
    private var environment: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var inputName: String = "images"
    private var outputName: String = "output0"
    private val decoder = YoloV8Decoder(
        inputSize = inputSize,
        confidenceThreshold = confidenceThreshold,
        iouThreshold = iouThreshold
    )
    private val generalProfile = DetectionProfile(
        confidenceThreshold = confidenceThreshold,
        priorityConfidenceThreshold = confidenceThreshold,
        iouThreshold = iouThreshold
    )
    private val outputBuffer = FloatArray((4 + CocoLabels.names.size) * YoloV8Decoder.anchorsFor(inputSize))

    val isLoaded: Boolean get() = session != null

    /** Load the ONNX model from assets. Returns the load time in milliseconds. */
    fun load(): Long {
        val startNs = System.nanoTime()
        val modelBytes = context.assets.open(modelAsset).use { it.readBytes() }
        val env = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions()
        try {
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            options.setIntraOpNumThreads(numThreads)
            options.setInterOpNumThreads(1)
            options.setMemoryPatternOptimization(true)
            val newSession = env.createSession(modelBytes, options)
            session = newSession
            environment = env
            inputName = newSession.inputNames.firstOrNull() ?: "images"
            outputName = newSession.outputNames.firstOrNull() ?: "output0"
            Log.i(
                TAG,
                String.format(
                    Locale.US,
                    "model loaded asset=%s bytes=%d input=%s output=%s inputSize=%d conf=%.2f skyPriorityConf=%.2f iou=%.2f threads=%d",
                    modelAsset,
                    modelBytes.size,
                    inputName,
                    outputName,
                    inputSize,
                    confidenceThreshold,
                    SkyObservationPolicy.SKY_PRIORITY_CONFIDENCE_THRESHOLD,
                    iouThreshold,
                    numThreads
                )
            )
        } finally {
            options.close()
        }
        return (System.nanoTime() - startNs) / 1_000_000L
    }

    /** Run one inference on the prepared input tensor and decode with the general profile. */
    fun detect(input: FloatArray, transform: LetterboxTransform): AiInferenceResult =
        detectWithProfile(input, transform, generalProfile)

    /** Run one inference and decode with a mode-specific profile without reloading the model. */
    fun detect(
        input: FloatArray,
        transform: LetterboxTransform,
        profile: DetectionProfile
    ): AiInferenceResult = detectWithProfile(input, transform, profile)

    private fun detectWithProfile(
        input: FloatArray,
        transform: LetterboxTransform,
        profile: DetectionProfile
    ): AiInferenceResult {
        val s = session ?: throw IllegalStateException("Model is not loaded")
        val env = environment ?: throw IllegalStateException("Environment is not ready")
        val shape = longArrayOf(1, 3, inputSize.toLong(), inputSize.toLong())
        val inputTensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(input), shape)
        try {
            val startNs = System.nanoTime()
            val result = s.run(mapOf(inputName to inputTensor))
            try {
                val outputTensor = result[0] as? OnnxTensor
                    ?: throw IllegalStateException("Model output is not a tensor")
                val buffer = outputTensor.floatBuffer
                if (buffer.remaining() < outputBuffer.size) {
                    throw IllegalStateException("Unexpected model output size: ${buffer.remaining()}")
                }
                buffer.get(outputBuffer)
                val inferenceMs = (System.nanoTime() - startNs) / 1_000_000f
                val decodeStartNs = System.nanoTime()
                val detections = decoder.decode(outputBuffer, transform, profile)
                val decodeMs = (System.nanoTime() - decodeStartNs) / 1_000_000f
                return AiInferenceResult(detections, inferenceMs, decodeMs)
            } finally {
                result.close()
            }
        } finally {
            inputTensor.close()
        }
    }

    fun close() {
        try {
            session?.close()
        } catch (error: Exception) {
            Log.w(TAG, "Failed to close model session", error)
        }
        session = null
        environment = null
    }

    companion object {
        private const val TAG = "MINOS_AI"
    }
}
