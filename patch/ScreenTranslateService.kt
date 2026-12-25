package com.mas.translate

import android.accessibilityservice.AccessibilityService
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.util.TypedValue
import android.os.Handler
import android.os.Looper
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions

class ScreenTranslateService : AccessibilityService() {
    private lateinit var windowManager: WindowManager
    private var floatingButton: TextView? = null
    private var resultPanel: View? = null
    private var translator: Translator? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var translating = false
    private var requestNumber = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.PERSIAN)
            .build()
        translator = Translation.getClient(options)
        addFloatingButton()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Translation starts only when the user taps the floating button.
    }

    override fun onInterrupt() {
        // Nothing to interrupt.
    }

    private fun addFloatingButton() {
        if (floatingButton != null) return
        val button = TextView(this).apply {
            text = "ترجمه صفحه"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(14), dp(10), dp(14), dp(10))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(0xFF2457C5.toInt())
                cornerRadius = dp(24).toFloat()
            }
            elevation = dp(8).toFloat()
            contentDescription = "Translate visible screen"
            setOnClickListener {
                showResult("در حال خواندن متن صفحه…")
                mainHandler.post { translateVisibleScreen() }
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            x = dp(8)
        }
        windowManager.addView(button, params)
        floatingButton = button
    }

    private fun translateVisibleScreen() {
        if (translating) {
            showResult("ترجمه قبلی هنوز تمام نشده است. چند لحظه صبر کنید.")
            return
        }
        val root = rootInActiveWindow
        if (root == null) {
            showResult("متنی از صفحه قابل دریافت نیست.")
            return
        }
        val parts = LinkedHashSet<String>()
        try {
            collectText(root, parts, 0, intArrayOf(0), intArrayOf(0))
        } catch (_: Exception) {
            showResult("خواندن متن صفحه ناموفق بود. دوباره تلاش کنید.")
            return
        }
        val source = parts.joinToString("\n").trim().take(7000)
        if (source.isBlank()) {
            showResult("متن قابل ترجمه‌ای در صفحه پیدا نشد.")
            return
        }
        val currentTranslator = translator
        if (currentTranslator == null) {
            showResult("مترجم آماده نیست. دسترسی‌پذیری برنامه را خاموش و روشن کنید.")
            return
        }

        translating = true
        val thisRequest = ++requestNumber
        showResult("در حال آماده‌سازی ترجمه…")
        val timeout = Runnable {
            if (translating && requestNumber == thisRequest) {
                translating = false
                showResult("پاسخی از موتور ترجمه دریافت نشد. اینترنت را بررسی کنید و دوباره بزنید.")
            }
        }
        mainHandler.postDelayed(timeout, 45000L)

        val chunks = splitText(source, 900)
        try {
            currentTranslator.downloadModelIfNeeded()
                .addOnSuccessListener {
                    if (!translating || requestNumber != thisRequest) return@addOnSuccessListener
                    translateChunks(currentTranslator, chunks, 0, mutableListOf(), thisRequest, timeout)
                }
                .addOnFailureListener { error ->
                    if (requestNumber != thisRequest) return@addOnFailureListener
                    mainHandler.removeCallbacks(timeout)
                    translating = false
                    showResult("دریافت مدل ترجمه ناموفق بود: ${error.localizedMessage ?: "اتصال اینترنت را بررسی کنید."}")
                }
        } catch (error: Exception) {
            mainHandler.removeCallbacks(timeout)
            translating = false
            showResult("خطا در راه‌اندازی مترجم: ${error.localizedMessage ?: "خطای نامشخص"}")
        }
    }

    private fun splitText(text: String, maxLength: Int): List<String> {
        val chunks = mutableListOf<String>()
        val current = StringBuilder()
        for (line in text.lines()) {
            var remaining = line.trim()
            while (remaining.isNotEmpty()) {
                val available = maxLength - current.length - 1
                if (available <= 0) {
                    chunks.add(current.toString().trim())
                    current.clear()
                    continue
                }
                if (remaining.length <= available) {
                    if (current.isNotEmpty()) current.append("\n")
                    current.append(remaining)
                    remaining = ""
                } else {
                    var cut = remaining.lastIndexOf(' ', available)
                    if (cut < available / 2) cut = available
                    val piece = remaining.substring(0, cut).trim()
                    if (piece.isNotEmpty()) {
                        if (current.isNotEmpty()) current.append("\n")
                        current.append(piece)
                    }
                    remaining = remaining.substring(cut).trim()
                    if (current.length >= maxLength - 100) {
                        chunks.add(current.toString().trim())
                        current.clear()
                    }
                }
            }
        }
        if (current.isNotEmpty()) chunks.add(current.toString().trim())
        return chunks.filter { it.isNotBlank() }
    }

    private fun translateChunks(
        currentTranslator: Translator,
        chunks: List<String>,
        index: Int,
        translatedParts: MutableList<String>,
        thisRequest: Int,
        timeout: Runnable
    ) {
        if (!translating || requestNumber != thisRequest) return
        if (index >= chunks.size) {
            mainHandler.removeCallbacks(timeout)
            translating = false
            showResult(translatedParts.joinToString("\n\n"))
            return
        }
        showResult("در حال ترجمه بخش " + (index + 1) + " از " + chunks.size + "…")
        currentTranslator.translate(chunks[index])
            .addOnSuccessListener { translated ->
                if (!translating || requestNumber != thisRequest) return@addOnSuccessListener
                translatedParts.add(translated)
                translateChunks(currentTranslator, chunks, index + 1, translatedParts, thisRequest, timeout)
            }
            .addOnFailureListener { error ->
                if (requestNumber != thisRequest) return@addOnFailureListener
                mainHandler.removeCallbacks(timeout)
                translating = false
                showResult("ترجمه بخش " + (index + 1) + " ناموفق بود: " + (error.localizedMessage ?: "خطای نامشخص"))
            }
    }

    private fun collectText(
        node: AccessibilityNodeInfo,
        output: MutableSet<String>,
        depth: Int,
        visited: IntArray,
        characters: IntArray
    ) {
        if (depth > 24 || visited[0] >= 350 || characters[0] >= 7000) return
        visited[0]++
        val value = node.text?.toString()?.trim().orEmpty()
        if (value.isNotEmpty() && output.add(value)) characters[0] += value.length
        val description = node.contentDescription?.toString()?.trim().orEmpty()
        if (description.isNotEmpty() && output.add(description)) characters[0] += description.length
        var index = 0
        while (index < node.childCount && visited[0] < 350 && characters[0] < 7000) {
            val child = node.getChild(index)
            if (child != null) {
                try {
                    collectText(child, output, depth + 1, visited, characters)
                } finally {
                    child.recycle()
                }
            }
            index++
        }
    }

    private fun showResult(message: String) {
        if (!::windowManager.isInitialized) return
        resultPanel?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
            resultPanel = null
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(0xFFF8FAFF.toInt())
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), 0xFFB8C8E8.toInt())
            }
            elevation = dp(12).toFloat()
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "ترجمه صفحه"
            setTextColor(0xFF17233D.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        }
        val refresh = TextView(this).apply {
            text = "تازه‌سازی"
            setTextColor(0xFF16834A.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            contentDescription = "ترجمه دوباره صفحه"
            setOnClickListener {
                if (translating) {
                    Toast.makeText(this@ScreenTranslateService, "ترجمه در حال انجام است؛ کمی صبر کنید.", Toast.LENGTH_SHORT).show()
                } else {
                    translateVisibleScreen()
                }
            }
        }
        val close = TextView(this).apply {
            text = "بستن"
            setTextColor(0xFF2457C5.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(8), dp(6), dp(4), dp(6))
            setOnClickListener { removeResultPanel() }
        }
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(refresh)
        header.addView(close)
        panel.addView(header)
        val scroll = ScrollView(this)
        val body = TextView(this).apply {
            text = message
            setTextColor(0xFF17233D.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(12), 0, dp(4))
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
        }
        scroll.addView(body)
        panel.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val params = WindowManager.LayoutParams(
            dp(320),
            dp(420),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }
        try {
            windowManager.addView(panel, params)
            resultPanel = panel
        } catch (error: Exception) {
            resultPanel = null
            Toast.makeText(
                this,
                "نمایش پنجره ناموفق بود: ${error.localizedMessage ?: "خطای دسترسی"}",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun removeResultPanel() {
        resultPanel?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        resultPanel = null
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        removeResultPanel()
        floatingButton?.let {
            try { windowManager.removeView(it) } catch (_: Exception) {}
        }
        floatingButton = null
        mainHandler.removeCallbacksAndMessages(null)
        translating = false
        translator?.close()
        translator = null
        super.onDestroy()
    }
}
