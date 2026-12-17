package com.example.minosskytracker.ai

import java.util.Locale

/** COCO 80-class labels used by the YOLOv8n model. */
object CocoLabels {
    val names: List<String> = listOf(
        "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
        "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat",
        "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack",
        "umbrella", "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball",
        "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket",
        "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
        "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair",
        "couch", "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse",
        "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink", "refrigerator",
        "book", "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush"
    )

    const val UNKNOWN = "UNKNOWN"

    /**
     * Display label for a COCO class id. The five MINOS sky categories use their
     * dedicated names; every other recognised COCO class uses its uppercase name.
     * UNKNOWN is returned only when the class id is outside the model's label set.
     */
    fun displayName(classId: Int): String {
        if (classId !in names.indices) return UNKNOWN
        return when (classId) {
            0 -> "PERSON"
            2 -> "CAR"
            4 -> "AIRPLANE"
            8 -> "BOAT"
            14 -> "BIRD"
            else -> names[classId].uppercase(Locale.US)
        }
    }
}
