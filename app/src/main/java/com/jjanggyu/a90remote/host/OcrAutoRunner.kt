package com.jjanggyu.a90remote.host

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import kotlin.random.Random

/**
 * 퀘스트·팝업의 글자를 읽어서 자동으로 눌러 주는 실행기.
 *
 * 1.5~2.4초 사이(매번 랜덤)마다 화면을 한 장 찍고
 *   → 한글 OCR로 글자를 읽고
 *   → "수락 / 완료 / 건너뛰기 / 확인 / 다음 / 재접속" 같은 글자를 찾으면
 *   → 그 글자 칸 안쪽 60%의 임의 지점을 눌러 준다.
 *
 * 사람이 누르는 것처럼 보이도록 간격·좌표를 매번 조금씩 다르게 잡는다.
 * 접근성 서비스가 켜져 있어야 화면 캡처·터치가 된다.
 */
object OcrAutoRunner {

    private const val TAG = "A90Ocr"
    private const val MIN_INTERVAL_MS = 1500L
    private const val MAX_INTERVAL_MS = 2400L
    private const val RETRY_MS = 600L

    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    private var running = false

    @Volatile
    var hits: Int = 0
        private set

    private var prevVisibleKeys: Set<String> = emptySet()

    private var keywords: List<String> = emptyList()
    private var recognizer: TextRecognizer? = null
    private var appContext: Context? = null
    private var busy = false

    val isRunning: Boolean
        get() = running

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            scan()
        }
    }

    fun start(context: Context, keywordText: String) {
        appContext = context.applicationContext
        keywords = parseKeywords(keywordText)
        if (running) {
            scheduleNext(MIN_INTERVAL_MS)
            return
        }
        running = true
        hits = 0
        HostState.ocrEnabled = true
        HostState.publish()
        Log.i(TAG, "start: $keywords")
        scheduleNext(MIN_INTERVAL_MS)
    }

    fun stop() {
        running = false
        busy = false
        handler.removeCallbacks(ticker)
        try {
            recognizer?.close()
        } catch (_: Throwable) {
        }
        recognizer = null
        appContext = null
        keywords = emptyList()
        prevVisibleKeys = emptySet()
        HostState.ocrEnabled = false
        HostState.publish()
    }

    /** 키워드만 바뀌었을 때(실행 중이면 다음 차례부터 새 목록을 쓴다) */
    fun updateKeywords(keywordText: String) {
        val parsed = parseKeywords(keywordText)
        if (parsed.isEmpty()) return
        keywords = parsed
    }

    private fun parseKeywords(text: String): List<String> =
        text.split(',', '\n', '/')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun scheduleNext(delayMs: Long) {
        handler.removeCallbacks(ticker)
        if (!running) return
        handler.postDelayed(ticker, delayMs)
    }

    /** 1.5~2.4초 사이의 다음 간격 */
    private fun nextDelay(): Long =
        MIN_INTERVAL_MS + Random.nextLong(MAX_INTERVAL_MS - MIN_INTERVAL_MS + 1)

    private fun scan() {
        if (!running) return
        if (busy) {
            scheduleNext(nextDelay())
            return
        }
        val service = RemoteAccessibilityService.instance
        if (service == null) {
            // 접근성이 꺼져 있으면 3초 뒤에 다시 본다(켜면 바로 이어서 동작).
            scheduleNext(3000L)
            return
        }
        busy = true
        service.captureBitmapForOcr { bitmap ->
            if (!running) {
                bitmap?.recycle()
                busy = false
                return@captureBitmapForOcr
            }
            if (bitmap == null) {
                busy = false
                scheduleNext(RETRY_MS)
                return@captureBitmapForOcr
            }
            recognize(bitmap)
        }
    }

    private fun recognize(bitmap: Bitmap) {
        val width = bitmap.width
        val height = bitmap.height
        val client = try {
            recognizer ?: TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                .also { recognizer = it }
        } catch (t: Throwable) {
            Log.w(TAG, "recognizer init failed", t)
            bitmap.recycle()
            busy = false
            scheduleNext(nextDelay())
            return
        }

        val image = InputImage.fromBitmap(bitmap, 0)
        client.process(image)
            .addOnSuccessListener { text ->
                val point = try {
                    pickPoint(text, width, height)
                } catch (t: Throwable) {
                    Log.w(TAG, "pick failed", t)
                    null
                }
                if (point != null) {
                    RemoteAccessibilityService.instance?.tap(point.first, point.second)
                    hits++
                    HostState.ocrHits = hits
                    HostState.publish()
                }
                bitmap.recycle()
                busy = false
                scheduleNext(nextDelay())
            }
            .addOnFailureListener { error ->
                Log.w(TAG, "ocr failed", error)
                bitmap.recycle()
                busy = false
                scheduleNext(nextDelay())
            }
    }

    /**
     * 키워드가 들어 있는 첫 글자 칸을 찾아 그 안쪽 60%의 임의 지점을 정규화 좌표로 돌려준다.
     */
    private fun pickPoint(text: Text, width: Int, height: Int): Pair<Double, Double>? {
        if (width <= 0 || height <= 0 || keywords.isEmpty()) return null
        val currentVisible = HashSet<String>()
        var chosenBox: Rect? = null
        var chosenText = ""

        for (block in text.textBlocks) {
            for (line in block.lines) {
                var matchedElement = false
                for (element in line.elements) {
                    if (!matches(element.text)) continue
                    val box = element.boundingBox ?: continue
                    val cy = box.centerY().toDouble() / height
                    if (cy < 0.07) continue
                    matchedElement = true
                    val key = boxKey(element.text, box, width, height)
                    currentVisible.add(key)
                    if (chosenBox == null && !prevVisibleKeys.contains(key)) {
                        chosenBox = box
                        chosenText = element.text
                    }
                }
                // 글자가 낱개로 쪼개져 있으면 줄 전체로 한 번 더 본다.
                if (!matchedElement && matches(line.text)) {
                    val box = line.boundingBox ?: continue
                    val cy = box.centerY().toDouble() / height
                    if (cy >= 0.07) {
                        val key = boxKey(line.text, box, width, height)
                        currentVisible.add(key)
                        if (chosenBox == null && !prevVisibleKeys.contains(key)) {
                            chosenBox = box
                            chosenText = line.text
                        }
                    }
                }
            }
        }

        val cleanChosen = chosenText.replace(" ", "").replace("\n", "")
        val isQuestTrigger = cleanChosen.contains("메인") || cleanChosen.contains("퀘스트")
        // 확인/건너뛰기 등 팝업·대화를 처리했으면 다음 스캔에서 메인을 다시 1번 누를 수 있게 비운다.
        prevVisibleKeys = if (chosenBox != null && !isQuestTrigger) {
            emptySet()
        } else {
            currentVisible
        }
        return chosenBox?.let { randomPointIn(it, width, height) }
    }

    private fun boxKey(raw: String, box: Rect, width: Int, height: Int): String {
        val clean = raw.replace(" ", "").replace("\n", "")
        val gx = ((box.centerX() * 20) / width).coerceIn(0, 20)
        val gy = ((box.centerY() * 20) / height).coerceIn(0, 20)
        return "$clean@$gx,$gy"
    }

    private fun matches(raw: String): Boolean {
        val text = raw.replace(" ", "").replace("\n", "")
        if (text.isEmpty()) return false
        for (keyword in keywords) {
            if (text.contains(keyword, ignoreCase = true)) return true
        }
        return false
    }

    /** 칸 안쪽 60% 범위의 임의 지점(가장자리에 걸리지 않게) */
    private fun randomPointIn(box: Rect, width: Int, height: Int): Pair<Double, Double>? {
        if (box.width() <= 0 || box.height() <= 0) return null
        val left = box.left + box.width() * 0.2f
        val right = box.left + box.width() * 0.8f
        val top = box.top + box.height() * 0.2f
        val bottom = box.top + box.height() * 0.8f
        val x = left + Random.nextFloat() * (right - left)
        val y = top + Random.nextFloat() * (bottom - top)
        val nx = (x / width).toDouble().coerceIn(0.01, 0.99)
        val ny = (y / height).toDouble().coerceIn(0.01, 0.99)
        return nx to ny
    }
}
