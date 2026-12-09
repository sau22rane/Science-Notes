package com.notedrop.app.latex

import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizer
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.recognition.Ink
import com.notedrop.app.model.Stroke

/**
 * Google ML Kit's on-device handwriting recognition (English), used as a second opinion: a word is typed
 * only when it and our model read the same word. On the validation and test lines that was ~95% right
 * (our confidence cut-off alone: ~78%), for slightly more words. The model (~20 MB) downloads once.
 */
object MlInk {
    private const val TAG = "MlInk"
    private val model by lazy {
        DigitalInkRecognitionModel.builder(DigitalInkRecognitionModelIdentifier.fromLanguageTag("en-US")!!).build()
    }
    @Volatile private var client: DigitalInkRecognizer? = null
    @Volatile private var fetching = false

    /** Starts the model download in the background if it isn't on the device yet. */
    fun prepare() {
        if (client != null || fetching) return
        fetching = true
        val mgr = RemoteModelManager.getInstance()
        mgr.isModelDownloaded(model).continueWithTask { t ->
            if (t.result == true) Tasks.forResult(null) else mgr.download(model, DownloadConditions.Builder().build())
        }.addOnCompleteListener { t ->
            fetching = false
            if (t.isSuccessful) Log.i(TAG, "ML Kit en-US model ready") else Log.w(TAG, "ML Kit model download failed", t.exception)
        }
    }

    private fun recognizer(): DigitalInkRecognizer? = client ?: synchronized(this) {
        client ?: run {
            if (!runCatching { Tasks.await(RemoteModelManager.getInstance().isModelDownloaded(model)) }.getOrDefault(false)) { prepare(); return null }
            DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(model).build()).also { client = it }
        }
    }

    /**
     * ML Kit's reading of [strokes] (page units; call off the main thread), or null when its model isn't
     * there (yet) or it fails: then the caller goes by our model's confidence alone.
     */
    fun read(strokes: List<Stroke>): String? {
        val rec = recognizer() ?: return null
        val ink = Ink.builder().apply {
            for (s in strokes) if (s.pointCount > 0) addStroke(Ink.Stroke.builder().apply {
                // the scale it was measured at (lowercase letters ~25 px)
                for (k in 0 until s.pointCount) addPoint(Ink.Point.create(s.points[k * 3] * 2.5f, s.points[k * 3 + 1] * 2.5f))
            }.build())
        }.build()
        return runCatching { Tasks.await(rec.recognize(ink)).candidates.firstOrNull()?.text ?: "" }
            .onFailure { Log.w(TAG, "ML Kit failed", it) }.getOrNull()
    }

    /** Lowercase words (letters, with ' or - inside), as both readers are compared. */
    fun words(text: String): List<String> =
        Regex("[A-Za-z]+(?:['’-][A-Za-z]+)*").findAll(text.replace(Regex("\\\\[A-Za-z]+"), " ")).map { it.value.lowercase() }.toList()
}
