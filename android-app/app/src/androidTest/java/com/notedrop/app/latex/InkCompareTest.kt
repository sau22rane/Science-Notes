package com.notedrop.app.latex

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognition
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModel
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognitionModelIdentifier
import com.google.mlkit.vision.digitalink.recognition.DigitalInkRecognizerOptions
import com.google.mlkit.vision.digitalink.recognition.Ink
import com.notedrop.app.model.Ink as PenInk
import com.notedrop.app.model.Stroke
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Reads the validation and test lines (androidTest assets, exported from training-data) with ML Kit
 * Digital Ink Recognition and with our model, on the Tab, and logs each reading and its time:
 *   EVAL <tab> key <tab> split <tab> mlkit text <tab> mlkit ms <tab> our text <tab> our ms
 * Scoring is done on the Mac against the references.
 */
@RunWith(AndroidJUnit4::class)
class InkCompareTest {
    @Test fun compare() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val lines = Json.parseToJsonElement(inst.context.assets.open("eval_lines.json").use { String(it.readBytes()) }).jsonArray
        val app = inst.targetContext

        val id = DigitalInkRecognitionModelIdentifier.fromLanguageTag("en-US")!!
        val model = DigitalInkRecognitionModel.builder(id).build()
        val t0 = System.currentTimeMillis()
        val mgr = RemoteModelManager.getInstance()
        // an earlier app version deleted the model's files but not ML Kit's record of them: start clean
        runCatching { Tasks.await(mgr.deleteDownloadedModel(model)) }
        Tasks.await(mgr.download(model, DownloadConditions.Builder().build()))
        // the download task can finish before the files are in place: wait until the model reports downloaded
        while (!Tasks.await(mgr.isModelDownloaded(model))) {
            check(System.currentTimeMillis() - t0 < 10 * 60_000) { "model download timed out" }
            Thread.sleep(2000)
        }
        Log.i(TAG, "MODEL en-US ready in ${System.currentTimeMillis() - t0} ms")
        Thread.sleep(3000)
        val rec = DigitalInkRecognition.getClient(DigitalInkRecognizerOptions.builder(model).build())
        HwRecognizer.read(app, emptyList()) // load our model before timing

        for (l in lines) {
            val o = l.jsonObject
            val pts = o["s"]!!.jsonArray.map { s -> s.jsonArray.map { it.jsonPrimitive.float } }
            val ink = Ink.builder().apply {
                for (s in pts) addStroke(Ink.Stroke.builder().apply {
                    for (k in 0 until s.size / 2) addPoint(Ink.Point.create(s[2 * k], s[2 * k + 1]))
                }.build())
            }.build()
            val a = System.nanoTime()
            val ml = Tasks.await(rec.recognize(ink)).candidates.firstOrNull()?.text ?: ""
            val b = System.nanoTime()
            // ours works in page units (lowercase letters ~10 high): 0.4 of the exported scale
            val strokes = pts.mapIndexed { i, s ->
                Stroke(i.toLong() + 1, PenInk.PEN, 0, 2.5f, FloatArray(s.size / 2 * 3) { j -> if (j % 3 == 2) 0.5f else s[j / 3 * 2 + j % 3] * 0.4f })
            }
            val ours = HwRecognizer.read(app, strokes).replace('\n', ' ')
            val c = System.nanoTime()
            Log.i(TAG, "EVAL\t${o["key"]!!.jsonPrimitive.content}\t${o["split"]!!.jsonPrimitive.content}\t$ml\t${(b - a) / 1_000_000}\t$ours\t${(c - b) / 1_000_000}")
        }
        rec.close()
        Log.i(TAG, "DONE ${lines.size}")
    }
    companion object { const val TAG = "InkCompare" }
}
