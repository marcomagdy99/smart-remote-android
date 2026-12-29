package com.antigravity.smartremote

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.wifi.WifiManager
import android.os.Bundle
import android.speech.RecognizerIntent
import android.text.Editable
import android.text.TextWatcher
import android.view.*
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class MainActivity : AppCompatActivity(), SensorEventListener {

    private lateinit var tv: SamsungClient
    private lateinit var senator: SenatorClient

    private lateinit var mainScroll: ScrollView
    private var pendingScrollToCurrent = false
    private lateinit var tvPage: LinearLayout
    private lateinit var senatorPage: LinearLayout
    private lateinit var channelsPage: LinearLayout
    private lateinit var settingsPage: LinearLayout
    private val navBtns = mutableListOf<LinearLayout>()

    private lateinit var statusPillText: TextView
    private lateinit var statusTitleText: TextView
    private lateinit var statusPillBox: LinearLayout
    private lateinit var statusDot: View
    private var tvWheelView: DpadWheelView? = null
    private var senWheelView: DpadWheelView? = null
    private lateinit var tvIpInput: EditText
    private lateinit var senIpInput: EditText
    private var tvOnline = false
    private var senOnline = false
    private lateinit var sleepSubText: TextView
    private lateinit var tvVolLabel: TextView
    private lateinit var tvVolSeek: SeekBar

    private var isClassic: Boolean = false

    // Channels UI
    private lateinit var nowPlayingText: TextView
    private lateinit var recentContainer: LinearLayout
    private lateinit var pinnedContainer: LinearLayout
    private lateinit var satSpinner: Spinner
    private lateinit var chSearch: EditText
    private lateinit var chListContainer: LinearLayout
    private lateinit var chCountLabel: TextView
    private lateinit var showMoreBtn: Button
    private var allChannels: List<ChannelItem> = emptyList()
    private var satMap: Map<Int, String> = emptyMap()
    private var satIndicesOrdered: List<Int> = emptyList()
    private var currentServiceId: String? = null
    private var chFilterMode: String = "all"
    private var displayLimit: Int = 150
    private val VOICE_REQ_CODE = 1001
    private val prefs by lazy { getSharedPreferences("remote_prefs", Context.MODE_PRIVATE) }

    // Sleep timer (the alarm itself lives in AlarmManager, so it survives the process)
    private var sleepMinutes: Int = 0

    // Mute TV during calls (settings checkbox; permission requested on enable only)
    private var callMuteChk: CheckBox? = null
    private var suppressCallMuteListener = false

    // Shake to Mute (active only while app is open)
    private var sensorManager: SensorManager? = null
    private var accelSensor: Sensor? = null
    private var gyroSensor: Sensor? = null
    private var airMouseActive = false
    private var lastAirMouseAt = 0L
    private var lastMuteTriggerAt = 0L

    // Theme colors (set in onCreate based on app_style: "neon" or "classic")
    private var bgTop = Color.parseColor("#0A1324")
    private var bgBot = Color.parseColor("#050811")
    private var glassBg = Color.parseColor("#182235")
    private var glassStroke = Color.parseColor("#2B3B55")
    private var btnDark = Color.parseColor("#141D2E")
    private val cyan = Color.parseColor("#38BDF8")
    private var purple = Color.parseColor("#A78BFA")
    private val redGlow = Color.parseColor("#EF4444")
    private val greenOn = Color.parseColor("#22C55E")
    private val textLight = Color.parseColor("#F1F5F9")
    private val textMuted = Color.parseColor("#94A3B8")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isClassic = prefs.getString("app_style", "neon") == "classic"
        if (isClassic) {
            bgTop = Color.parseColor("#0B1120")
            bgBot = Color.parseColor("#0B1120")
            glassBg = Color.parseColor("#131C2E")
            glassStroke = Color.parseColor("#233044")
            btnDark = Color.parseColor("#1E293B")
            purple = cyan
        }
        tv = RemoteClients.tv(this)
        senator = RemoteClients.senator(this)
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        accelSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        gyroSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        applyKeepScreenOn(prefs.getBoolean("keep_screen_on", false))

        // Outer root with vertical bottom bar + scrollable content
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(bgTop, bgBot, bgBot)
            )
            fitsSystemWindows = true
        }
        ViewCompat.setOnApplyWindowInsetsListener(outer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        mainScroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(16))
        }
        mainScroll.addView(content)

        // Top Bar: Glowing Red Power | Connected Pill | HDMI Input
        content.addView(buildTopBar())

        tvPage = buildTvPage()
        senatorPage = buildSenatorPage().apply { visibility = View.GONE }
        channelsPage = buildChannelsPage().apply { visibility = View.GONE }
        settingsPage = buildSettingsPage().apply { visibility = View.GONE }

        content.addView(tvPage)
        content.addView(senatorPage)
        content.addView(channelsPage)
        content.addView(settingsPage)

        outer.addView(mainScroll)
        outer.addView(buildBottomNav())

        setContentView(outer)
        switchNav(0)
        refreshStatus()
        tv.prewarm()
        if (prefs.getBoolean("notif_remote_enabled", false)) RemoteNotifHelper.show(this)
        // Restore a TV volume ducked for a call that ended while we were not running.
        CallMuteController.reconcile(this)
        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    private fun extractYouTubeId(text: String): String? {
        val patterns = listOf(
            Regex("(?:v=|youtu\\.be/|/shorts/|/live/|/embed/)([A-Za-z0-9_-]{11})")
        )
        for (p in patterns) p.find(text)?.let { return it.groupValues[1] }
        return null
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val vid = extractYouTubeId(shared)
        if (vid != null) {
            toast("Casting YouTube to TV...")
            tv.launchYouTubeVideo(vid) { res ->
                runOnUiThread {
                    toast(if (res.isSuccess) "Sent to Samsung TV" else "Cast error: ${res.exceptionOrNull()?.message}")
                }
            }
        } else {
            toast("No YouTube video link found")
        }
    }

    private fun buildTopBar(): LinearLayout {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = glassCard(glassBg, glassStroke, 24)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }

        // Red glowing circular Power Off All button
        val powerCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener {
                tapFx(it)
                toast("Powering off TV & Receiver...")
                sendTvKey("KEY_POWER")
                sendSenKey("POWER")
            }
        }
        val powerCircle = TextView(this).apply {
            text = "⏻"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            val gd = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                colors = intArrayOf(Color.parseColor("#FF6B6B"), redGlow, Color.parseColor("#B91C1C"))
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = dp(26).toFloat()
            }
            background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#55FFFFFF")), gd, null)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }
        powerCol.addView(powerCircle)
        bar.addView(powerCol)

        // Center Connected pill
        statusPillBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = glassCard(Color.parseColor("#14283D"), cyan, 18, 1.5f)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(10)
                marginEnd = dp(10)
            }
            setOnClickListener {
                tapFx(it)
                refreshStatus()
                toast("Refreshing status...")
            }
        }
        statusDot = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(greenOn) }
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) }
        }
        val pillCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        statusTitleText = TextView(this).apply {
            text = "Checking..."
            textSize = 10.5f
            setTextColor(cyan)
            setTypeface(null, Typeface.BOLD)
        }
        pillCol.addView(statusTitleText)
        statusPillText = TextView(this).apply {
            text = "Samsung TV & Senator"
            textSize = 11.5f
            setTextColor(textLight)
            maxLines = 1
        }
        pillCol.addView(statusPillText)
        statusPillBox.addView(statusDot)
        statusPillBox.addView(pillCol)
        bar.addView(statusPillBox)

        // Right HDMI / Source circular button
        val hdmiBtn = TextView(this).apply {
            text = "HDMI"
            textSize = 10.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(cyan)
            gravity = Gravity.CENTER
            background = RippleDrawable(
                ColorStateList.valueOf(Color.parseColor("#4438BDF8")),
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(btnDark)
                    setStroke(dp(1), glassStroke)
                },
                null
            )
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            setOnClickListener {
                tapFx(it)
                sendTvKey("KEY_SOURCE")
                toast("TV Source")
            }
        }
        bar.addView(hdmiBtn)
        return bar
    }

    private fun addDpad(parent: LinearLayout, dev: String) {
        val send: (String) -> Unit = if (dev == "tv") ::sendTvKey else ::sendSenKey
        val kUp = if (dev == "tv") "KEY_UP" else "UP"
        val kDn = if (dev == "tv") "KEY_DOWN" else "DOWN"
        val kLt = if (dev == "tv") "KEY_LEFT" else "LEFT"
        val kRt = if (dev == "tv") "KEY_RIGHT" else "RIGHT"
        val kOk = if (dev == "tv") "KEY_ENTER" else "OK"
        val kBack = if (dev == "tv") "KEY_RETURN" else "EXIT"
        val kMenu = if (dev == "tv") "KEY_HOME" else "MENU"
        val kExit = if (dev == "tv") "KEY_EXIT" else "EXIT"
        val kSrc = if (dev == "tv") "KEY_SOURCE" else "SAT"

        if (isClassic) {
            val box = makeCard().apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(12)
                }
            }
            box.addView(makeRow(
                Space(this),
                makeActionBtn("▲", btnDark, textLight) { send(kUp) },
                Space(this)
            ))
            box.addView(makeRow(
                makeActionBtn("◀", btnDark, textLight) { send(kLt) },
                makeActionBtn("OK", cyan, bgBot) { send(kOk) },
                makeActionBtn("▶", btnDark, textLight) { send(kRt) }
            ))
            box.addView(makeRow(
                makeActionBtn("Back", btnDark, textLight) { send(kBack) },
                makeActionBtn("▼", btnDark, textLight) { send(kDn) },
                makeActionBtn(if (dev == "tv") "Exit" else "Menu", btnDark, textLight) { send(if (dev == "tv") kExit else kMenu) }
            ))
            parent.addView(box)
            return
        }

        val dpadTopRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dpadTopRow.addView(makeSmallPill("BACK") { send(kBack) })
        dpadTopRow.addView(Space(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        dpadTopRow.addView(makeSmallPill(if (dev == "tv") "HOME" else "MENU") { send(kMenu) })
        parent.addView(dpadTopRow)

        val wheel = DpadWheelView(this) { dir ->
            when (dir) {
                "UP" -> send(kUp); "DOWN" -> send(kDn)
                "LEFT" -> send(kLt); "RIGHT" -> send(kRt)
                else -> send(kOk)
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        if (dev == "tv") tvWheelView = wheel else senWheelView = wheel
        parent.addView(wheel)

        val dpadBotRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(14)
            }
        }
        dpadBotRow.addView(makeSmallPill("EXIT") { send(kExit) })
        dpadBotRow.addView(Space(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        dpadBotRow.addView(makeSmallPill(if (dev == "tv") "SOURCE" else "SAT") { send(kSrc) })
        parent.addView(dpadBotRow)
    }

    private fun buildTvPage(): LinearLayout {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Quick Action Cards row (Wake TV | Movie | Sleep)
        val macrosRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        macrosRow.addView(makeMacroCard("⚡ Wake TV", "Turn on TV (WoL)", cyan) {
            toast("Sending Wake-on-LAN...")
            tv.wakeOnLan { res ->
                runOnUiThread { toast(if (res.isSuccess) "Wake signal sent" else "WoL failed: ${res.exceptionOrNull()?.message}") }
            }
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8) })

        macrosRow.addView(makeMacroCard("🎬 Movie", "Netflix + Vol 22", purple) {
            toast("Movie mode: Netflix + Vol 22")
            tv.launchApp("3201907018807") { res ->
                runOnUiThread {
                    if (res.isFailure) toastErrorThrottled("Netflix failed: ${res.exceptionOrNull()?.message}")
                }
            }
            tv.setVolume(22) { res ->
                runOnUiThread {
                    if (res.isFailure) toastErrorThrottled("Volume failed: ${res.exceptionOrNull()?.message}")
                }
            }
        }.apply { (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8) })

        val sleepCard = makeMacroCard("🌙 Sleep", "Off", Color.parseColor("#64748B")) {
            cycleSleepTimer()
        }
        sleepSubText = sleepCard.getChildAt(1) as TextView
        macrosRow.addView(sleepCard)
        page.addView(macrosRow)

        // Samsung TV Controls card: Power / Source / Home + Apps + Volume slider
        val tvCard = makeCard().apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        tvCard.addView(makeRow(
            makeActionBtn("Power", redGlow, Color.WHITE) { sendTvKey("KEY_POWER") },
            makeActionBtn("Source", btnDark, cyan) { sendTvKey("KEY_SOURCE") },
            makeActionBtn("Home", btnDark, textLight) { sendTvKey("KEY_HOME") }
        ))
        tvCard.addView(makeAppRow(
            makeAppBtn("YouTube", R.drawable.ic_yt) { launchTvApp("111299001912", "YouTube") },
            makeAppBtn("TizenTube", R.drawable.ic_tizentube) { launchTvApp("Ha1vWFG0bV.TizenTubeStandalone", "TizenTube") },
            makeAppBtn("Netflix", R.drawable.ic_nf) { launchTvApp("3201907018807", "Netflix") },
            makeAppBtn("Prime", R.drawable.ic_prime) { launchTvApp("3201910019365", "Prime Video") },
            makeAppBtn("Shahid", R.drawable.ic_shahid_real) { launchTvApp("111477000821", "Shahid") }
        ))

        val volBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = glassCard(btnDark, glassStroke, 12)
        }
        tvVolLabel = TextView(this).apply { text = "TV Volume: --"; textSize = 12.5f; setTextColor(cyan) }
        tvVolSeek = SeekBar(this).apply {
            max = 100; progress = 15
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { tvVolLabel.text = "TV Volume: $p" }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    tv.setVolume(sb?.progress ?: 15) { res ->
                        runOnUiThread {
                            if (res.isFailure) {
                                toastErrorThrottled("Volume failed: ${res.exceptionOrNull()?.message}")
                                refreshStatus()
                            }
                        }
                    }
                }
            })
        }
        volBox.addView(tvVolLabel); volBox.addView(tvVolSeek)
        tvCard.addView(volBox)
        page.addView(tvCard)

        // Samsung TV D-Pad
        addDpad(page, "tv")

        // Samsung TV Vol row
        val volRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = glassCard(glassBg, glassStroke, 20)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
            addView(makeRoundBtn("−", cyan, dp(48)) { sendTvKey("KEY_VOLDOWN") })
            addView(Space(this@MainActivity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
            addView(makeSmallPill("🔇 MUTE") { sendTvKey("KEY_MUTE") })
            addView(Space(this@MainActivity).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
            addView(makeRoundBtn("+", cyan, dp(48)) { sendTvKey("KEY_VOLUP") })
        }
        page.addView(volRow)

        // Smooth Touchpad with D-Pad (55ms) / Relative Mouse Trackpad toggle
        val padCard = makeCard()
        var padMouseMode = false
        val padModeDpad = makeButton("D-Pad (55ms)", cyan, bgBot)
        val padModeMouse = makeButton("🖱 Mouse (Browser)", btnDark, textLight)
        lateinit var touchPadRef: TextView
        var airBtnRef: Button? = null
        fun setPadMode(mouse: Boolean) {
            padMouseMode = mouse
            styleBtn(padModeDpad, if (!mouse) cyan else btnDark, if (!mouse) bgBot else textLight)
            styleBtn(padModeMouse, if (mouse) cyan else btnDark, if (mouse) bgBot else textLight)
            airBtnRef?.visibility = if (mouse) View.VISIBLE else View.GONE
            if (!mouse && airMouseActive) { airMouseActive = false; updateGyroListener() }
            touchPadRef.text = if (mouse) "TRACKPAD (Mouse)\nSlide to glide cursor • Tap to Click"
            else "TOUCHPAD (D-Pad)\nSwipe to Move • Tap for OK"
        }
        padModeDpad.setOnClickListener { setPadMode(false) }
        padModeMouse.setOnClickListener { setPadMode(true) }
        padCard.addView(makeRow(padModeDpad, padModeMouse))

        // Air Mouse (Gyroscope) Hold-to-Point button (visible only in Mouse mode)
        val airBtn = makeButton("🪄 Hold to Point (Air Mouse)", btnDark, cyan).apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply {
                bottomMargin = dp(8)
            }
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.parent.requestDisallowInterceptTouchEvent(true)
                        airMouseActive = true
                        styleBtn(this, cyan, bgBot)
                        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                        updateGyroListener()
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        airMouseActive = false
                        styleBtn(this, btnDark, cyan)
                        updateGyroListener()
                        v.parent.requestDisallowInterceptTouchEvent(false)
                        true
                    }
                    else -> false
                }
            }
        }
        airBtnRef = airBtn
        padCard.addView(airBtn)

        val touchPad = TextView(this).apply {
            text = "TOUCHPAD (D-Pad)\nSwipe to Move • Tap for OK"
            gravity = Gravity.CENTER
            textSize = 13f
            setTextColor(textMuted)
            background = glassCard(btnDark, if (isClassic) glassStroke else cyan, 16, 1.5f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(130)).apply {
                bottomMargin = dp(10)
            }
            var startX = 0f; var startY = 0f
            var lastStepX = 0f; var lastStepY = 0f
            var lastSendAt = 0L
            var moved = false
            val stepPx = dp(28).toFloat()

            setOnTouchListener { v, event ->
                v.parent.requestDisallowInterceptTouchEvent(true)
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = event.x; startY = event.y
                        lastStepX = event.x; lastStepY = event.y
                        moved = false
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val now = System.currentTimeMillis()
                        val dx = event.x - lastStepX
                        val dy = event.y - lastStepY
                        if (padMouseMode) {
                            if (now - lastSendAt > 25L && (abs(dx) > 1f || abs(dy) > 1f)) {
                                moved = true
                                lastSendAt = now
                                tv.sendMouseMove((dx * 2.2f).toInt(), (dy * 2.2f).toInt())
                                lastStepX = event.x; lastStepY = event.y
                            }
                            return@setOnTouchListener true
                        }
                        if ((abs(dx) > stepPx || abs(dy) > stepPx) && now - lastSendAt > 55L) {
                            moved = true
                            lastSendAt = now
                            if (abs(dx) > abs(dy)) sendTvKey(if (dx > 0) "KEY_RIGHT" else "KEY_LEFT")
                            else sendTvKey(if (dy > 0) "KEY_DOWN" else "KEY_UP")
                            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            lastStepX = event.x; lastStepY = event.y
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved && abs(event.x - startX) < dp(12) && abs(event.y - startY) < dp(12)) {
                            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                            if (padMouseMode) {
                                tv.sendMouseClick { res ->
                                    runOnUiThread {
                                        if (res.isFailure) toastErrorThrottled("TV Error: ${res.exceptionOrNull()?.message}")
                                    }
                                }
                            } else sendTvKey("KEY_ENTER")
                        }
                        v.parent.requestDisallowInterceptTouchEvent(false)
                        true
                    }
                    else -> false
                }
            }
        }
        touchPadRef = touchPad
        padCard.addView(touchPad)
        padCard.addView(makeActionBtn("⌨ Send Text to Samsung TV", btnDark, cyan) { showSendTextDialog() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44))
        })
        page.addView(padCard)
        return page
    }

    private fun buildSenatorPage(): LinearLayout {
        val page = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Header
        val head = makeCard().apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
            addView(TextView(this@MainActivity).apply {
                text = "Senator BLACK AI"
                textSize = 14f; setTypeface(null, Typeface.BOLD); setTextColor(purple)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(makeSmallPill("⏻ Receiver Power") { sendSenKey("POWER") })
        }
        page.addView(head)

        // Senator D-Pad
        addDpad(page, "senator")

        // Twin Vertical Rockers: VOL (+/- + MUTE) | CH (▲/▼ + Pg+/Pg-)
        val rockersRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(12)
            }
        }
        val volRocker = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = glassCard(glassBg, glassStroke, 20)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(12) }
            addView(TextView(this@MainActivity).apply {
                text = "VOL"; textSize = 11f; setTextColor(cyan); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(6))
            })
            addView(makeRoundBtn("+", cyan, dp(50)) { sendSenKey("VOL_UP") })
            addView(Space(this@MainActivity).apply { layoutParams = LinearLayout.LayoutParams(1, dp(8)) })
            addView(makeRoundBtn("−", cyan, dp(50)) { sendSenKey("VOL_DOWN") })
            addView(Space(this@MainActivity).apply { layoutParams = LinearLayout.LayoutParams(1, dp(8)) })
            addView(makeSmallPill("🔇 MUTE") { sendSenKey("MUTE") })
        }
        val chRocker = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = glassCard(glassBg, glassStroke, 20)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(this@MainActivity).apply {
                text = "CH"; textSize = 11f; setTextColor(purple); setTypeface(null, Typeface.BOLD); setPadding(0, 0, 0, dp(6))
            })
            addView(makeRoundBtn("▲", purple, dp(50)) { sendSenKey("CH_UP") })
            addView(Space(this@MainActivity).apply { layoutParams = LinearLayout.LayoutParams(1, dp(8)) })
            addView(makeRoundBtn("▼", purple, dp(50)) { sendSenKey("CH_DOWN") })
            addView(Space(this@MainActivity).apply { layoutParams = LinearLayout.LayoutParams(1, dp(8)) })
            val pgRow = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.HORIZONTAL }
            pgRow.addView(makeSmallPill("Pg+") { sendSenKey("PAGE_UP") }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply { marginEnd = dp(4) }
            })
            pgRow.addView(makeSmallPill("Pg-") { sendSenKey("PAGE_DOWN") }.apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32))
            })
            addView(pgRow)
        }
        rockersRow.addView(volRocker)
        rockersRow.addView(chRocker)
        page.addView(rockersRow)

        // Senator Shortcuts + Numpad
        val senCard = makeCard()
        senCard.addView(makeRow(
            makeActionBtn("Audio", btnDark, textLight) { sendSenKey("AUDIO") },
            makeActionBtn("Sub", btnDark, textLight) { sendSenKey("SUBTITLE") },
            makeActionBtn("Pause", btnDark, textLight) { sendSenKey("PAUSE") },
            makeActionBtn("Find", btnDark, textLight) { sendSenKey("FIND") }
        ))
        senCard.addView(makeRow(
            makeActionBtn("YouTube", btnDark, cyan) { sendSenKey("YOUTUBE") },
            makeActionBtn("Apps", btnDark, textLight) { sendSenKey("APPS") },
            makeActionBtn("USB", btnDark, textLight) { sendSenKey("USB") },
            makeActionBtn("FAV", btnDark, textLight) { sendSenKey("FAV") }
        ))
        for (r in listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("EXIT", "0", "OK"))) {
            senCard.addView(makeRow(*r.map { k ->
                makeActionBtn(k, btnDark, if (k == "OK") cyan else textLight) { sendSenKey(k) }
            }.toTypedArray()))
        }
        page.addView(senCard)
        return page
    }

    private fun buildChannelsPage(): LinearLayout {
        val card = makeCard()

        nowPlayingText = TextView(this).apply {
            text = "Now Playing: --"
            textSize = 13f
            setTextColor(cyan)
            setTypeface(null, Typeface.BOLD)
            background = glassCard(Color.parseColor("#0F3D5E"), cyan, 12, 1.5f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        card.addView(nowPlayingText)

        recentContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        card.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(recentContainer)
        })

        card.addView(makeRow(
            makeActionBtn("EPG", btnDark, cyan) { showCurrentEpg() },
            makeActionBtn("🔎 EPG", btnDark, purple) { showEpgSearchSheet() },
            makeActionBtn("Now & Next", btnDark, cyan) { showNowAndNextDialog() }
        ))
        card.addView(makeRow(
            makeActionBtn("Signal", btnDark, textLight) { showSignalDialog() },
            makeActionBtn("TPs", btnDark, textLight) { showTransponders() },
            makeActionBtn("Backup", btnDark, textLight) { backupChannelsDb() }
        ))

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        satSpinner = Spinner(this).apply {
            background = glassCard(btnDark, glassStroke, 10)
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                    (view as? TextView)?.setTextColor(textLight)
                    renderChannels()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        val refBtn = makeActionBtn("🔄", btnDark, cyan) { loadChannels(true) }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(44))
        }
        topRow.addView(satSpinner); topRow.addView(refBtn)
        card.addView(topRow)

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        chSearch = EditText(this).apply {
            hint = "Search channel name or number..."
            setHintTextColor(textMuted); setTextColor(textLight)
            background = glassCard(btnDark, glassStroke, 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { displayLimit = 150; renderChannels() }
            })
        }
        val micBtn = makeActionBtn("🎤", btnDark, purple) { startVoiceSearch() }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(44))
        }
        searchRow.addView(chSearch); searchRow.addView(micBtn)
        card.addView(searchRow)

        pinnedContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        card.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(pinnedContainer)
        })

        val bAll = makeButton("All", cyan, bgBot)
        val bHd = makeButton("HD", btnDark, textLight)
        val bFree = makeButton("Free", btnDark, textLight)
        val bFav = makeButton("★ Fav", btnDark, textLight)
        val bAz = makeButton("A–Z", btnDark, textLight)
        fun setFilter(mode: String) {
            chFilterMode = mode; displayLimit = 150
            styleBtn(bAll, if (mode == "all") cyan else btnDark, if (mode == "all") bgBot else textLight)
            styleBtn(bHd, if (mode == "hd") cyan else btnDark, if (mode == "hd") bgBot else textLight)
            styleBtn(bFree, if (mode == "free") cyan else btnDark, if (mode == "free") bgBot else textLight)
            styleBtn(bFav, if (mode == "fav") cyan else btnDark, if (mode == "fav") bgBot else textLight)
            styleBtn(bAz, if (mode == "az") cyan else btnDark, if (mode == "az") bgBot else textLight)
            renderChannels()
        }
        bAll.setOnClickListener { setFilter("all") }
        bHd.setOnClickListener { setFilter("hd") }
        bFree.setOnClickListener { setFilter("free") }
        bFav.setOnClickListener { setFilter("fav") }
        bAz.setOnClickListener { setFilter("az") }
        card.addView(makeRow(bAll, bHd, bFree, bFav, bAz))

        chCountLabel = TextView(this).apply {
            text = "Tap 🔄 to load • Long-press channel to pin"
            textSize = 11.5f; setTextColor(textMuted)
            setPadding(0, dp(2), 0, dp(6))
        }
        card.addView(chCountLabel)

        chListContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        card.addView(chListContainer)

        showMoreBtn = makeActionBtn("Show More", btnDark, cyan) {
            displayLimit += 200; renderChannels()
        }.apply {
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply { topMargin = dp(8) }
        }
        card.addView(showMoreBtn)
        return card
    }

    private fun buildSettingsPage(): LinearLayout {
        val card = makeCard()
        card.addView(TextView(this).apply {
            text = "Device & App Settings"
            textSize = 16f; setTypeface(null, Typeface.BOLD); setTextColor(textLight)
            setPadding(0, 0, 0, dp(12))
        })
        tvIpInput = EditText(this).apply {
            setText(tv.ip); hint = "Samsung TV IP"; setTextColor(textLight); setHintTextColor(textMuted)
            background = glassCard(btnDark, glassStroke, 10); setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        senIpInput = EditText(this).apply {
            setText(senator.ip); hint = "Senator IP"; setTextColor(textLight); setHintTextColor(textMuted)
            background = glassCard(btnDark, glassStroke, 10); setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        val keepChk = CheckBox(this).apply {
            text = "Keep screen on"
            setTextColor(textLight)
            isChecked = prefs.getBoolean("keep_screen_on", false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("keep_screen_on", checked).apply()
                applyKeepScreenOn(checked)
            }
        }
        card.addView(TextView(this).apply { text = "Samsung TV IP"; textSize = 12f; setTextColor(textMuted) })
        card.addView(tvIpInput.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(4); bottomMargin = dp(12) } })
        card.addView(TextView(this).apply { text = "Senator Receiver IP"; textSize = 12f; setTextColor(textMuted) })
        card.addView(senIpInput.apply { layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(4); bottomMargin = dp(12) } })
        card.addView(keepChk.apply { setPadding(0, dp(4), 0, dp(4)) })
        val notifChk = CheckBox(this).apply {
            text = "Notification Remote (Vol / Mute / CH)"
            setTextColor(textLight)
            isChecked = prefs.getBoolean("notif_remote_enabled", false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("notif_remote_enabled", checked).apply()
                if (checked) {
                    if (android.os.Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) {
                        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2001)
                    } else {
                        RemoteNotifHelper.show(this@MainActivity)
                        toast("Notification remote enabled")
                    }
                } else {
                    RemoteNotifHelper.cancel(this@MainActivity)
                    toast("Notification remote hidden")
                }
            }
        }
        card.addView(notifChk.apply { setPadding(0, dp(4), 0, dp(4)) })
        val shakeChk = CheckBox(this).apply {
            text = "Shake to Mute (app open)"
            setTextColor(textLight)
            isChecked = prefs.getBoolean("shake_mute_enabled", false)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean("shake_mute_enabled", checked).apply()
                updateAccelListener()
                toast(if (checked) "Shake to Mute enabled" else "Shake to Mute disabled")
            }
        }
        card.addView(shakeChk.apply { setPadding(0, dp(4), 0, dp(4)) })
        val callMuteCheck = CheckBox(this).apply {
            text = "Mute TV during calls"
            setTextColor(textLight)
            isChecked = CallMuteController.isEnabled(this@MainActivity) &&
                CallMuteController.hasPermission(this@MainActivity)
            setOnCheckedChangeListener { _, checked ->
                if (suppressCallMuteListener) return@setOnCheckedChangeListener
                if (checked) {
                    if (CallMuteController.hasPermission(this@MainActivity)) {
                        CallMuteController.setEnabled(this@MainActivity, true)
                        toast("TV will mute during phone calls")
                    } else {
                        // Permission is asked only now, when the feature is turned on.
                        requestPermissions(
                            arrayOf(android.Manifest.permission.READ_PHONE_STATE), 2002
                        )
                    }
                } else {
                    CallMuteController.setEnabled(this@MainActivity, false)
                    toast("Mute during calls off")
                }
            }
        }
        callMuteChk = callMuteCheck
        card.addView(callMuteCheck.apply { setPadding(0, dp(4), 0, dp(2)) })
        card.addView(TextView(this).apply {
            text = "Lowers TV volume to 0 when a phone call rings or starts and " +
                "restores it after. Needs the Phone permission to detect call state " +
                "only; caller numbers are never read or stored. WhatsApp/VoIP " +
                "calls are not covered."
            textSize = 11f; setTextColor(textMuted)
            setPadding(dp(28), 0, 0, dp(12))
        })
        card.addView(TextView(this).apply {
            text = "App Style"; textSize = 12f; setTextColor(textMuted)
            setPadding(0, dp(4), 0, dp(6))
        })
        card.addView(makeRow(
            makeActionBtn("New (Neon)", if (!isClassic) cyan else btnDark, if (!isClassic) bgBot else textLight) {
                if (isClassic) { prefs.edit().putString("app_style", "neon").apply(); recreate() }
            },
            makeActionBtn("Classic (Old)", if (isClassic) cyan else btnDark, if (isClassic) bgBot else textLight) {
                if (!isClassic) { prefs.edit().putString("app_style", "classic").apply(); recreate() }
            }
        ))
        card.addView(makeRow(
            makeActionBtn("Auto-Find IPs", btnDark, cyan) { autoDiscoverIps() },
            makeActionBtn("Save IPs", cyan, bgBot) {
                tv.ip = tvIpInput.text.toString().trim()
                senator.ip = senIpInput.text.toString().trim()
                refreshStatus()
                toast("Saved")
            }
        ))
        card.addView(makeRow(
            makeActionBtn("Reset TV Pairing", btnDark, Color.parseColor("#F87171")) {
                AlertDialog.Builder(this)
                    .setTitle("Reset TV Pairing?")
                    .setMessage(
                        "Forgets the pinned TV certificate and pairing token. " +
                            "Use this after resetting or replacing the TV; " +
                            "the next connection pairs again and pins the new certificate."
                    )
                    .setPositiveButton("Reset") { _, _ ->
                        tv.resetPairing()
                        toast("TV pairing reset — next key press pairs again")
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            },
            makeActionBtn("Diagnostics", btnDark, cyan) { runDiagnostics() }
        ))
        card.addView(TextView(this).apply {
            text = "Pinned Channels Backup"; textSize = 12f; setTextColor(textMuted)
            setPadding(0, dp(8), 0, dp(6))
        })
        card.addView(makeRow(
            makeActionBtn("Export Pinned", btnDark, cyan) { exportPinned() },
            makeActionBtn("Import Pinned", btnDark, textLight) { showImportPinnedDialog() }
        ))
        card.addView(makeRow(
            makeActionBtn("🩺 Diagnostics", btnDark, cyan) { runDiagnostics() },
            makeActionBtn("🔒 Receiver Locks", btnDark, textLight) { showLockSettings() }
        ))
        return card
    }

    private fun buildBottomNav(): LinearLayout {
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = glassCard(Color.parseColor("#11192B"), glassStroke, 0)
            setPadding(dp(6), dp(8), dp(6), dp(8))
        }
        val items = listOf(
            "TV" to "📺",
            "Receiver" to "📡",
            "Channels" to "☰",
            "Settings" to "⚙"
        )
        items.forEachIndexed { idx, (label, icon) ->
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setPadding(dp(4), dp(6), dp(4), dp(6))
                addView(TextView(this@MainActivity).apply { text = icon; textSize = 18f; gravity = Gravity.CENTER })
                addView(TextView(this@MainActivity).apply { text = label; textSize = 11f; gravity = Gravity.CENTER; setTypeface(null, Typeface.BOLD) })
                setOnClickListener { tapFx(it); switchNav(idx) }
            }
            navBtns.add(col)
            nav.addView(col)
        }
        return nav
    }

    private fun switchNav(idx: Int) {
        tvPage.visibility = if (idx == 0) View.VISIBLE else View.GONE
        senatorPage.visibility = if (idx == 1) View.VISIBLE else View.GONE
        channelsPage.visibility = if (idx == 2) View.VISIBLE else View.GONE
        settingsPage.visibility = if (idx == 3) View.VISIBLE else View.GONE
        navBtns.forEachIndexed { i, col ->
            val active = i == idx
            (col.getChildAt(1) as TextView).setTextColor(if (active) (if (isClassic) bgBot else cyan) else textMuted)
            col.background = if (active) {
                if (isClassic) glassCard(cyan, cyan, 12, 1f)
                else glassCard(Color.parseColor("#1838BDF8"), cyan, 12, 1f)
            } else null
        }
        if (idx == 2) {
            if (allChannels.isEmpty()) loadChannels(false)
            else focusCurrentChannel()
        }
    }

    private fun focusCurrentChannel() {
        val cur = allChannels.firstOrNull { it.id == currentServiceId } ?: return
        val satIdxPos = satIndicesOrdered.indexOf(cur.satIndex)
        if (satIdxPos >= 0) {
            pendingScrollToCurrent = true
            if (satSpinner.selectedItemPosition != satIdxPos) satSpinner.setSelection(satIdxPos)
            else renderChannels()
        } else {
            pendingScrollToCurrent = true
            renderChannels()
        }
    }

    private fun showNumpadDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackgroundColor(bgBot)
        }
        for (r in listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("EXIT", "0", "OK"))) {
            val row = makeRow(*r.map { k ->
                makeActionBtn(k, btnDark, if (k == "OK") cyan else textLight) { sendSenKey(k) }
            }.toTypedArray())
            box.addView(row)
        }
        AlertDialog.Builder(this).setTitle("Number Pad").setView(box).setPositiveButton("Close", null).show()
    }

    private fun showVolumeDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(16), dp(20), dp(8)) }
        val lbl = TextView(this).apply { text = "TV Volume"; setTextColor(cyan); textSize = 14f }
        val seek = SeekBar(this).apply {
            max = 100; progress = tvVolSeek.progress
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { lbl.text = "TV Volume: $p" }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    tv.setVolume(sb?.progress ?: 15) { res ->
                        runOnUiThread {
                            if (res.isFailure) {
                                toastErrorThrottled("Volume failed: ${res.exceptionOrNull()?.message}")
                                refreshStatus()
                            }
                        }
                    }
                }
            })
        }
        box.addView(lbl); box.addView(seek)
        AlertDialog.Builder(this).setTitle("Samsung TV Volume").setView(box).setPositiveButton("Done", null).show()
    }

    private fun showSendTextDialog() {
        val input = EditText(this).apply { hint = "Type text for Samsung TV..." }
        AlertDialog.Builder(this)
            .setTitle("Send Text to TV")
            .setView(input)
            .setPositiveButton("Send") { _, _ ->
                val txt = input.text.toString()
                if (txt.isNotEmpty()) tv.sendText(txt) { res ->
                    runOnUiThread { toast(if (res.isSuccess) "Text sent" else "Error") }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private data class PendingReminder(
        val serviceId: String,
        val chName: String,
        val title: String,
        val triggerAtMs: Long,
        val label: String
    )

    private var pendingReminder: PendingReminder? = null
    private val REMINDER_PERM_REQ = 2002

    /**
     * Reminders arrive as notifications, so POST_NOTIFICATIONS is requested at the moment the
     * user taps the bell. A decline is respected: the reminder is not scheduled at all.
     */
    private fun scheduleReminder(serviceId: String, chName: String, title: String, triggerAtMs: Long, label: String) {
        if (EpgReminderHelper.canPostNotifications(this)) {
            EpgReminderHelper.schedule(this, serviceId, chName, title, triggerAtMs)
            toast("Reminder set for $label")
            return
        }
        pendingReminder = PendingReminder(serviceId, chName, title, triggerAtMs, label)
        requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REMINDER_PERM_REQ)
    }

    private fun cycleSleepTimer() {
        sleepMinutes = when (sleepMinutes) { 0 -> 30; 30 -> 60; else -> 0 }
        if (sleepMinutes == 0) {
            SleepTimerHelper.cancel(this)
            prefs.edit().remove("sleep_until_ms").remove("sleep_minutes").apply()
            sleepSubText.text = "Off"
            toast("Sleep timer canceled")
            return
        }
        val triggerAt = System.currentTimeMillis() + sleepMinutes * 60_000L
        prefs.edit().putLong("sleep_until_ms", triggerAt).putInt("sleep_minutes", sleepMinutes).apply()
        SleepTimerHelper.schedule(this, triggerAt)
        sleepSubText.text = "${sleepMinutes}m left"
        toast("Sleep timer: $sleepMinutes min")
    }

    /** The alarm outlives the activity, so the label is rebuilt from the saved deadline. */
    private fun refreshSleepLabel() {
        val until = prefs.getLong("sleep_until_ms", 0L)
        if (until > System.currentTimeMillis()) {
            sleepMinutes = prefs.getInt("sleep_minutes", 30)
            val left = ((until - System.currentTimeMillis() + 59_999L) / 60_000L).toInt().coerceAtLeast(1)
            sleepSubText.text = "${left}m left"
        } else {
            if (until != 0L) prefs.edit().remove("sleep_until_ms").remove("sleep_minutes").apply()
            sleepMinutes = 0
            sleepSubText.text = "Off"
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 2002) {
            if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                CallMuteController.setEnabled(this, true)
                toast("TV will mute during phone calls")
            } else {
                suppressCallMuteListener = true
                callMuteChk?.isChecked = false
                suppressCallMuteListener = false
                toast("Mute during calls needs the Phone permission to detect calls")
            }
        }
        if (requestCode == 2001 && grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            RemoteNotifHelper.show(this)
            toast("Notification remote enabled")
        }
        if (requestCode == REMINDER_PERM_REQ) {
            val reminder = pendingReminder
            pendingReminder = null
            if (reminder == null) return
            if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                EpgReminderHelper.schedule(this, reminder.serviceId, reminder.chName, reminder.title, reminder.triggerAtMs)
                toast("Reminder set for ${reminder.label}")
            } else {
                toast("Reminder not set - notifications are off for Smart Remote")
            }
        }
    }

    private fun startVoiceSearch() {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Say channel name...")
            }
            @Suppress("DEPRECATION")
            startActivityForResult(intent, VOICE_REQ_CODE)
        } catch (_: Exception) {
            toast("Voice search not available")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == VOICE_REQ_CODE && resultCode == RESULT_OK) {
            val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            if (!spoken.isNullOrBlank()) {
                switchNav(2)
                chSearch.setText(spoken)
                toast("Searching: $spoken")
            }
        }
    }

    private fun getRecentList(): MutableList<Pair<String, String>> {
        val raw = prefs.getString("recent_channels", "") ?: ""
        if (raw.isBlank()) return mutableListOf()
        return raw.split("\n").mapNotNull { line ->
            val parts = line.split("|", limit = 2)
            if (parts.size == 2) parts[0] to parts[1] else null
        }.toMutableList()
    }

    private fun pushRecent(id: String, name: String) {
        val list = getRecentList().filter { it.first != id }.toMutableList()
        list.add(0, id to name)
        val trimmed = list.take(5)
        prefs.edit().putString("recent_channels", trimmed.joinToString("\n") { "${it.first}|${it.second}" }).apply()
        renderRecent()
    }

    private fun renderRecent() {
        if (!::recentContainer.isInitialized) return
        recentContainer.removeAllViews()
        val list = getRecentList()
        if (list.isEmpty()) return
        for ((savedId, savedName) in list) {
            val isCur = savedId == currentServiceId
            val chip = makeActionBtn("↺ $savedName", if (isCur) Color.parseColor("#0F3D5E") else btnDark, if (isCur) cyan else textLight) {
                senator.switchChannel(savedId) { res ->
                    runOnUiThread {
                        if (res.isSuccess) {
                            currentServiceId = savedId
                            pushRecent(savedId, savedName)
                            updateNowPlaying()
                            renderChannels()
                        } else {
                            toastErrorThrottled("Zap failed: ${res.exceptionOrNull()?.message}")
                        }
                    }
                }
            }.apply {
                textSize = 11.5f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { marginEnd = dp(6) }
                setPadding(dp(10), 0, dp(10), 0)
            }
            recentContainer.addView(chip)
        }
    }

    private fun tcpOpen(host: String, port: Int, timeoutMs: Int = 1200): Boolean = try {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), timeoutMs) }
        true
    } catch (_: Exception) { false }

    private fun runDiagnostics() {
        toast("Running diagnostics...")
        Thread {
            val tvIp = tv.ip
            val senIp = senator.ip
            val tvWs = tcpOpen(tvIp, 8002)
            val tvVol = tcpOpen(tvIp, 9197)
            val tvDial = tcpOpen(tvIp, 8080)
            val senPort = tcpOpen(senIp, 20000)
            val notifOk = if (android.os.Build.VERSION.SDK_INT >= 33) {
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == android.content.pm.PackageManager.PERMISSION_GRANTED
            } else true
            val cacheFile = java.io.File(filesDir, "channels_cache.json")
            val cacheStatus = if (cacheFile.exists()) "✅ ${cacheFile.length() / 1024} KB cached" else "⚠ Empty (tap 🔄 in Channels)"

            val report = buildString {
                appendLine("📺 Samsung TV ($tvIp)")
                appendLine("  • Remote (8002): ${if (tvWs) "✅ Open" else "❌ Unreachable (TV off/cold standby)"}")
                appendLine("  • Volume (9197): ${if (tvVol) "✅ Open" else "❌ Unreachable"}")
                appendLine("  • YouTube Cast (8080): ${if (tvDial) "✅ Open" else "⚠ Closed (will use 8001 fallback)"}")
                appendLine("  • Wake MAC: ${tv.mac}")
                appendLine()
                appendLine("📡 Senator Receiver ($senIp)")
                appendLine("  • Control (20000): ${if (senPort) "✅ Open" else "❌ Unreachable (close G-MScreen if open)"}")
                appendLine("  • Channel Cache: $cacheStatus")
                appendLine()
                appendLine("📱 Phone Permissions")
                appendLine("  • Notifications: ${if (notifOk) "✅ Granted" else "❌ Denied (needed for Remote/Reminders)"}")
            }

            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("Diagnostics")
                    .setMessage(report.trim())
                    .setPositiveButton("OK", null)
                    .show()
            }
        }.start()
    }

    private fun exportPinned() {
        val raw = prefs.getString("pinned_channels", "") ?: ""
        if (raw.isBlank()) { toast("No pinned channels yet"); return }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "SmartRemote Pinned Channels")
            putExtra(Intent.EXTRA_TEXT, raw)
        }
        startActivity(Intent.createChooser(intent, "Export Pinned Channels"))
    }

    private fun showImportPinnedDialog() {
        val input = EditText(this).apply {
            hint = "Paste exported lines (id|name)"
            minLines = 3
            setTextColor(textLight); setHintTextColor(textMuted)
        }
        AlertDialog.Builder(this)
            .setTitle("Import Pinned Channels")
            .setView(input)
            .setPositiveButton("Import") { _, _ ->
                val valid = input.text.toString().lines().map { it.trim() }.filter { it.contains("|") }
                if (valid.isEmpty()) { toast("No valid entries found"); return@setPositiveButton }
                prefs.edit().putString("pinned_channels", valid.joinToString("\n")).apply()
                renderPinned()
                toast("Imported ${valid.size} pinned channels")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun getPinnedList(): MutableList<Pair<String, String>> {
        val raw = prefs.getString("pinned_channels", "") ?: ""
        if (raw.isBlank()) return mutableListOf()
        return raw.split("\n").mapNotNull { line ->
            val parts = line.split("|", limit = 2)
            if (parts.size == 2) parts[0] to parts[1] else null
        }.toMutableList()
    }

    private fun togglePin(ch: ChannelItem) {
        val list = getPinnedList()
        val existingIdx = list.indexOfFirst { it.first == ch.id || it.second.equals(ch.name, true) }
        if (existingIdx >= 0) { list.removeAt(existingIdx); toast("Unpinned: ${ch.name}") }
        else { list.add(ch.id to ch.name); toast("Pinned: ${ch.name}") }
        prefs.edit().putString("pinned_channels", list.joinToString("\n") { "${it.first}|${it.second}" }).apply()
        renderPinned()
    }

    private fun renderPinned() {
        pinnedContainer.removeAllViews()
        val pinnedList = getPinnedList()
        if (pinnedList.isEmpty()) return
        for ((savedId, savedName) in pinnedList) {
            val match = allChannels.firstOrNull { it.id == savedId }
                ?: allChannels.firstOrNull { it.name.equals(savedName, true) }
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = RippleDrawable(
                    ColorStateList.valueOf(Color.parseColor("#4438BDF8")),
                    glassCard(Color.parseColor("#0F3D5E"), cyan, 12, 1f),
                    null
                )
                setPadding(dp(6), dp(4), dp(10), dp(4))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { marginEnd = dp(6) }
                val logo = makeChannelLogoView(savedName).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(24), dp(20)).apply { marginEnd = dp(6) }
                }
                addView(logo)
                addView(TextView(this@MainActivity).apply {
                    text = savedName; textSize = 11.5f; setTextColor(cyan); setTypeface(null, Typeface.BOLD)
                })
                setOnClickListener {
                    tapFx(it)
                    val targetId = match?.id ?: savedId
                    senator.switchChannel(targetId) { res ->
                        runOnUiThread {
                            if (res.isSuccess) { currentServiceId = targetId; pushRecent(targetId, savedName); updateNowPlaying(); renderChannels() }
                            else toastErrorThrottled("Zap failed: ${res.exceptionOrNull()?.message}")
                        }
                    }
                }
            }
            chip.setOnLongClickListener {
                val cur = getPinnedList()
                val idx = cur.indexOfFirst { it.first == savedId && it.second == savedName }
                if (idx >= 0) {
                    AlertDialog.Builder(this).setTitle(savedName)
                        .setItems(arrayOf("Move Left ◀", "Move Right ▶", "Unpin")) { _, which ->
                            when (which) {
                                0 -> if (idx > 0) java.util.Collections.swap(cur, idx, idx - 1)
                                1 -> if (idx < cur.size - 1) java.util.Collections.swap(cur, idx, idx + 1)
                                2 -> cur.removeAt(idx)
                            }
                            prefs.edit().putString("pinned_channels", cur.joinToString("\n") { "${it.first}|${it.second}" }).apply()
                            renderPinned()
                        }.show()
                }
                true
            }
            pinnedContainer.addView(chip)
        }
    }

    private fun parseHHMM(s: String): Int? {
        val parts = s.split(":")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        return h * 60 + m
    }

    private fun isNowPlaying(ev: EpgEvent, nowMin: Int): Boolean {
        if (ev.dayIndex != 0) return false
        val st = parseHHMM(ev.start) ?: return false
        val en = parseHHMM(ev.end) ?: return false
        return if (en >= st) nowMin in st until en else (nowMin >= st || nowMin < en)
    }

    private fun showNowAndNextDialog() {
        val pinned = getPinnedList().take(8)
        if (pinned.isEmpty()) { toast("Pin channels first (long-press)"); return }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassCard(bgBot, glassStroke, 20, 1.2f)
            setPadding(dp(16), dp(16), dp(16), dp(12))
        }
        root.addView(TextView(this).apply {
            text = "Now & Next (Pinned)"
            textSize = 16f; setTypeface(null, Typeface.BOLD); setTextColor(cyan)
            setPadding(0, 0, 0, dp(10))
        })

        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(380))
            addView(listBox)
        }
        root.addView(scroll)

        val dialog = AlertDialog.Builder(this).setView(root).create()
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        root.addView(makeActionBtn("Close", btnDark, cyan) { dialog.dismiss() }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply { topMargin = dp(10) }
        })
        dialog.show()

        val cal = java.util.Calendar.getInstance()
        val nowMin = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)

        for ((savedId, savedName) in pinned) {
            val match = allChannels.firstOrNull { it.id == savedId }
                ?: allChannels.firstOrNull { it.name.equals(savedName, true) }
            val targetId = match?.id ?: savedId

            val rowCard = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = glassCard(btnDark, glassStroke, 12, 1f)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                }
                addView(makeChannelLogoView(savedName))
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            col.addView(TextView(this).apply {
                text = savedName; textSize = 13f; setTypeface(null, Typeface.BOLD); setTextColor(textLight)
            })
            val nowTxt = TextView(this).apply { text = "Loading..."; textSize = 12f; setTextColor(cyan) }
            val nextTxt = TextView(this).apply { text = ""; textSize = 11f; setTextColor(textMuted) }
            col.addView(nowTxt)
            col.addView(nextTxt)
            rowCard.addView(col)
            rowCard.setOnClickListener {
                tapFx(it)
                senator.switchChannel(targetId) { res ->
                    runOnUiThread {
                        if (res.isSuccess) {
                            currentServiceId = targetId
                            pushRecent(targetId, savedName)
                            updateNowPlaying()
                            renderChannels()
                            dialog.dismiss()
                        }
                    }
                }
            }
            listBox.addView(rowCard)

            senator.getEpgEvents(targetId) { res ->
                runOnUiThread {
                    if (res.isFailure) {
                        nowTxt.text = "EPG unavailable"
                        nowTxt.setTextColor(textMuted)
                        return@runOnUiThread
                    }
                    val events = res.getOrDefault(emptyList())
                    val liveIdx = events.indexOfFirst { isNowPlaying(it, nowMin) }
                    if (liveIdx >= 0) {
                        val cur = events[liveIdx]
                        nowTxt.text = "● ${cur.start}–${cur.end}  ${cur.title}"
                        val nxt = events.getOrNull(liveIdx + 1)
                        nextTxt.text = if (nxt != null) "Next: ${nxt.start}  ${nxt.title}" else ""
                    } else if (events.isNotEmpty()) {
                        val first = events[0]
                        nowTxt.text = "${first.start}–${first.end}  ${first.title}"
                        val nxt = events.getOrNull(1)
                        nextTxt.text = if (nxt != null) "Next: ${nxt.start}  ${nxt.title}" else ""
                    } else {
                        nowTxt.text = "No EPG data"
                        nowTxt.setTextColor(textMuted)
                    }
                }
            }
        }
    }

    private fun showEpgSearchSheet() {
        if (allChannels.isEmpty()) { toast("Load channels first"); return }
        val dlg = android.app.Dialog(this)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)

        var cancelled = false
        var scopePinnedOnly = false

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.parseColor("#0F172A"))
                setStroke(dp(1), glassStroke)
                val r = dp(22).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(dp(16), dp(10), dp(16), dp(16))
        }

        // Drag handle
        sheet.addView(View(this).apply {
            background = glassCard(Color.parseColor("#334155"), Color.TRANSPARENT, 4, 0f)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(12)
            }
        })

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(10))
        }
        header.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(this@MainActivity).apply {
                text = "Search 7-Day EPG"
                textSize = 17f; setTextColor(textLight); setTypeface(null, Typeface.BOLD)
            })
            addView(TextView(this@MainActivity).apply {
                text = "Find a match, movie, or show across channels"
                textSize = 11.5f; setTextColor(textMuted)
            })
        })
        header.addView(TextView(this).apply {
            text = "✕"; textSize = 15f; setTextColor(textMuted); gravity = Gravity.CENTER
            background = glassCard(Color.parseColor("#1E293B"), glassStroke, 20)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            setOnClickListener { dlg.dismiss() }
        })
        sheet.addView(header)

        // Search input + Search button
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        val queryInput = EditText(this).apply {
            hint = "Match, movie, or show name..."
            setHintTextColor(textMuted)
            setTextColor(textLight)
            textSize = 14f
            isSingleLine = true
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
            background = glassCard(btnDark, glassStroke, 10)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(8) }
        }
        val searchBtn = makeActionBtn("Search", cyan, bgBot) {}.apply {
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(44))
        }
        searchRow.addView(queryInput)
        searchRow.addView(searchBtn)
        sheet.addView(searchRow)

        // Scope pills
        val scopeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        val statusText = TextView(this).apply {
            text = "Ready • Scans up to 40 EPG channels (cached 15 min)"
            textSize = 11.5f; setTextColor(textMuted)
            setPadding(dp(2), 0, dp(2), dp(8))
        }
        val allPill = makeActionBtn("EPG Channels (40)", cyan, bgBot) {}.apply {
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply { marginEnd = dp(6) }
        }
        val favPill = makeActionBtn("Pinned & Fav", btnDark, textMuted) {}.apply {
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f)
        }
        fun updatePills() {
            allPill.background = glassCard(if (!scopePinnedOnly) cyan else btnDark, if (!scopePinnedOnly) cyan else glassStroke, 10)
            allPill.setTextColor(if (!scopePinnedOnly) bgBot else textMuted)
            favPill.background = glassCard(if (scopePinnedOnly) cyan else btnDark, if (scopePinnedOnly) cyan else glassStroke, 10)
            favPill.setTextColor(if (scopePinnedOnly) bgBot else textMuted)
        }
        allPill.setOnClickListener { scopePinnedOnly = false; updatePills() }
        favPill.setOnClickListener { scopePinnedOnly = true; updatePills() }
        scopeRow.addView(allPill)
        scopeRow.addView(favPill)
        sheet.addView(scopeRow)
        sheet.addView(statusText)

        // Results list
        val resultsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val maxListH = (resources.displayMetrics.heightPixels * 0.48).toInt()
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, maxListH)
            addView(resultsBox)
        }
        sheet.addView(scroll)

        val dayFmt = java.text.SimpleDateFormat("EEE", java.util.Locale.ENGLISH)
        val nowCal = java.util.Calendar.getInstance()
        val nowMin = nowCal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + nowCal.get(java.util.Calendar.MINUTE)

        fun addResultCard(ch: ChannelItem, ev: EpgEvent) {
            val isLive = ev.dayIndex == 0 && isNowPlaying(ev, nowMin)
            val dayLabel = if (ev.dayIndex == 0) "Today" else {
                val dc = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, ev.dayIndex) }
                dayFmt.format(dc.time)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = glassCard(if (isLive) Color.parseColor("#132A3E") else btnDark, if (isLive) cyan else glassStroke, 12)
                setPadding(dp(10), dp(9), dp(10), dp(9))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(7)
                }
            }
            row.addView(makeChannelLogoView(ch.name).apply {
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(10) }
            })
            val info = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
            }
            info.addView(TextView(this).apply {
                text = ev.title
                textSize = 13.5f; setTypeface(null, Typeface.BOLD); setTextColor(textLight)
                maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END
            })
            info.addView(TextView(this).apply {
                text = "${ch.name} (#${ch.num}) • $dayLabel ${ev.start}–${ev.end}" + (if (isLive) " • ● LIVE" else "")
                textSize = 11f; setTextColor(if (isLive) cyan else textMuted)
                setPadding(0, dp(2), 0, 0)
            })
            row.addView(info)

            val btns = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
            val goBtn = makeActionBtn("Go", cyan, bgBot) {
                senator.switchChannel(ch.id) { res ->
                    runOnUiThread {
                        if (res.isSuccess) {
                            currentServiceId = ch.id
                            pushRecent(ch.id, ch.name)
                            updateNowPlaying()
                            toast("Switched to ${ch.name}")
                            dlg.dismiss()
                        } else {
                            toast("Zap failed: ${res.exceptionOrNull()?.message}")
                        }
                    }
                }
            }.apply {
                textSize = 11f; setPadding(dp(10), 0, dp(10), 0)
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(30))
            }
            btns.addView(goBtn)

            if (!isLive) {
                val stMin = parseHHMM(ev.start)
                if (stMin != null) {
                    val target = java.util.Calendar.getInstance().apply {
                        add(java.util.Calendar.DAY_OF_YEAR, ev.dayIndex)
                        set(java.util.Calendar.HOUR_OF_DAY, stMin / 60)
                        set(java.util.Calendar.MINUTE, stMin % 60)
                        set(java.util.Calendar.SECOND, 0)
                        add(java.util.Calendar.MINUTE, -5)
                    }
                    if (target.timeInMillis > System.currentTimeMillis()) {
                        btns.addView(makeActionBtn("🔔", Color.parseColor("#2A2618"), Color.parseColor("#FACC15")) {
                            scheduleReminder(ch.id, ch.name, ev.title, target.timeInMillis, "$dayLabel ${ev.start}")
                        }.apply {
                            textSize = 12f
                            layoutParams = LinearLayout.LayoutParams(dp(64), dp(28)).apply { topMargin = dp(4) }
                        })
                    }
                }
            }
            row.addView(btns)
            resultsBox.addView(row)
        }

        fun runSearch() {
            val q = queryInput.text.toString().trim()
            if (q.length < 2) { toast("Type at least 2 characters"); return }
            resultsBox.removeAllViews()
            cancelled = false

            val pinnedIds = getPinnedList().map { it.first }.toSet()
            val curSat = allChannels.firstOrNull { it.id == currentServiceId }?.satIndex
            val candidates = if (scopePinnedOnly) {
                allChannels.filter { it.id in pinnedIds || it.favBit > 0 }.distinctBy { it.id }
            } else {
                val epgOnly = allChannels.filter { it.epg }
                val ordered = epgOnly.sortedBy {
                    when {
                        it.id in pinnedIds -> 0
                        it.favBit > 0 -> 1
                        curSat != null && it.satIndex == curSat -> 2
                        else -> 3
                    }
                }
                ordered.take(40)
            }
            if (candidates.isEmpty()) {
                statusText.text = "No matching channels to scan"
                return
            }

            var idx = 0
            var found = 0
            var failed = 0
            fun stepNext() {
                if (cancelled) return
                if (idx >= candidates.size) {
                    statusText.text = "Done • $found match${if (found == 1) "" else "es"} across ${candidates.size} channels" +
                        if (failed > 0) " • $failed channel(s) did not answer" else ""
                    if (found == 0) {
                        resultsBox.addView(TextView(this).apply {
                            text = "No programs matched \"$q\"."
                            textSize = 13f; setTextColor(textMuted); gravity = Gravity.CENTER
                            setPadding(dp(8), dp(24), dp(8), dp(24))
                        })
                    }
                    return
                }
                val ch = candidates[idx++]
                statusText.text = "Scanning $idx/${candidates.size} (${ch.name}) • $found found..."
                senator.getEpgEvents(ch.id) { res ->
                    runOnUiThread {
                        if (cancelled) return@runOnUiThread
                        if (res.isFailure) failed++
                        val evs = res.getOrDefault(emptyList())
                        for (ev in evs) {
                            if (ev.title.contains(q, ignoreCase = true)) {
                                found++
                                addResultCard(ch, ev)
                            }
                        }
                        stepNext()
                    }
                }
            }
            stepNext()
        }

        searchBtn.setOnClickListener { runSearch() }
        queryInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                runSearch(); true
            } else false
        }
        dlg.setOnDismissListener { cancelled = true }

        dlg.setContentView(sheet, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dlg.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.65f)
        }
        dlg.show()
    }

    private fun showCurrentEpg() {
        val id = currentServiceId ?: run { toast("Load channels first"); return }
        val chName = allChannels.firstOrNull { it.id == id }?.name ?: "Channel"
        toast("Loading EPG...")
        senator.getEpgEvents(id) { res ->
            runOnUiThread {
                res.onFailure { toast("EPG error: ${it.message}"); return@runOnUiThread }
                val events = res.getOrDefault(emptyList())
                val cal = java.util.Calendar.getInstance()
                val nowMin = cal.get(java.util.Calendar.HOUR_OF_DAY) * 60 + cal.get(java.util.Calendar.MINUTE)

                val root = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = glassCard(bgBot, glassStroke, 20, 1.2f)
                    setPadding(dp(16), dp(16), dp(16), dp(12))
                }

                // Header
                val header = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(12)
                    }
                    addView(TextView(this@MainActivity).apply {
                        text = "📅 $chName"
                        textSize = 16f; setTypeface(null, Typeface.BOLD); setTextColor(cyan)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    addView(TextView(this@MainActivity).apply {
                        text = "Daily EPG"
                        textSize = 11f; setTextColor(textMuted)
                    })
                }
                root.addView(header)

                val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                val dayTabsRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                }
                val days = events.map { it.dayIndex }.distinct().sorted()
                val dayBtns = mutableMapOf<Int, Button>()
                val dayFmt = java.text.SimpleDateFormat("EEE dd", java.util.Locale.ENGLISH)

                fun renderEpgDay(selDay: Int) {
                    dayBtns.forEach { (d, btn) ->
                        styleBtn(btn, if (d == selDay) cyan else btnDark, if (d == selDay) bgBot else textMuted)
                    }
                    listBox.removeAllViews()
                    val dayEvents = events.filter { it.dayIndex == selDay }
                    if (dayEvents.isEmpty()) {
                        listBox.addView(TextView(this).apply {
                            text = "No EPG data for this day"
                            textSize = 13f; setTextColor(textMuted)
                            setPadding(0, dp(16), 0, dp(16)); gravity = Gravity.CENTER
                        })
                        return
                    }
                    var liveFound = false
                    for (ev in dayEvents) {
                        val isLive = !liveFound && isNowPlaying(ev, nowMin)
                        if (isLive) liveFound = true

                        val card = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            background = glassCard(
                                if (isLive) Color.parseColor("#0F3D5E") else btnDark,
                                if (isLive) cyan else glassStroke,
                                12,
                                if (isLive) 2f else 1f
                            )
                            setPadding(dp(12), dp(10), dp(12), dp(10))
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                bottomMargin = dp(6)
                            }
                        }

                        // Vertical timeline dot + time
                        card.addView(View(this).apply {
                            background = GradientDrawable().apply {
                                shape = GradientDrawable.OVAL
                                setColor(if (isLive) cyan else glassStroke)
                            }
                            layoutParams = LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(10) }
                        })

                        val infoCol = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        infoCol.addView(TextView(this).apply {
                            text = "${ev.start} – ${ev.end}"
                            textSize = 11.5f
                            setTextColor(if (isLive) cyan else textMuted)
                            setTypeface(null, if (isLive) Typeface.BOLD else Typeface.NORMAL)
                        })
                        infoCol.addView(TextView(this).apply {
                            text = ev.title
                            textSize = if (isLive) 14f else 13f
                            setTextColor(if (isLive) Color.WHITE else textLight)
                            setTypeface(null, if (isLive) Typeface.BOLD else Typeface.NORMAL)
                            setPadding(0, dp(2), 0, 0)
                        })
                        card.addView(infoCol)

                        if (isLive) {
                            card.addView(TextView(this).apply {
                                text = "● LIVE"
                                textSize = 10.5f; setTypeface(null, Typeface.BOLD); setTextColor(bgBot)
                                background = glassCard(cyan, cyan, 12, 0f)
                                setPadding(dp(8), dp(4), dp(8), dp(4))
                            })
                        } else {
                            card.addView(TextView(this).apply {
                                text = "🔔"
                                textSize = 12f
                                setPadding(dp(6), 0, 0, 0)
                            })
                            card.setOnClickListener {
                                val stMin = parseHHMM(ev.start) ?: return@setOnClickListener
                                val target = java.util.Calendar.getInstance().apply {
                                    add(java.util.Calendar.DAY_OF_YEAR, ev.dayIndex)
                                    set(java.util.Calendar.HOUR_OF_DAY, stMin / 60)
                                    set(java.util.Calendar.MINUTE, stMin % 60)
                                    set(java.util.Calendar.SECOND, 0)
                                    add(java.util.Calendar.MINUTE, -5)
                                }
                                if (target.timeInMillis <= System.currentTimeMillis()) {
                                    toast("Program already started or too soon")
                                    return@setOnClickListener
                                }
                                AlertDialog.Builder(this)
                                    .setTitle("Set Reminder")
                                    .setMessage("Remind me 5 min before:\n${ev.title} (${ev.start})?")
                                    .setPositiveButton("Remind") { _, _ ->
                                        scheduleReminder(id, chName, ev.title, target.timeInMillis, ev.start)
                                    }
                                    .setNegativeButton("Cancel", null)
                                    .show()
                            }
                        }
                        listBox.addView(card)
                    }
                }

                if (days.isNotEmpty()) {
                    for (d in days) {
                        val dc = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, d) }
                        val lbl = if (d == 0) "Today" else dayFmt.format(dc.time)
                        val btn = makeActionBtn(lbl, if (d == days.first()) cyan else btnDark, if (d == days.first()) bgBot else textMuted) {
                            renderEpgDay(d)
                        }.apply {
                            textSize = 11f
                            setPadding(dp(10), 0, dp(10), 0)
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { marginEnd = dp(6) }
                        }
                        dayBtns[d] = btn
                        dayTabsRow.addView(btn)
                    }
                    root.addView(HorizontalScrollView(this).apply {
                        isHorizontalScrollBarEnabled = false
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            bottomMargin = dp(10)
                        }
                        addView(dayTabsRow)
                    })
                    renderEpgDay(days.first())
                } else {
                    listBox.addView(TextView(this).apply {
                        text = "No EPG data for this channel"
                        textSize = 13f; setTextColor(textMuted)
                        setPadding(0, dp(16), 0, dp(16)); gravity = Gravity.CENTER
                    })
                }

                val scroll = ScrollView(this).apply {
                    isVerticalScrollBarEnabled = false
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(380))
                    addView(listBox)
                }
                root.addView(scroll)

                val dialog = AlertDialog.Builder(this).setView(root).create()
                dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))

                root.addView(makeActionBtn("Close", btnDark, cyan) { dialog.dismiss() }.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(42)).apply {
                        topMargin = dp(10)
                    }
                })
                dialog.show()
            }
        }
    }

    private fun showTransponders() {
        toast("Loading transponders...")
        senator.getTransponders { res ->
            runOnUiThread {
                res.onSuccess { list ->
                    AlertDialog.Builder(this).setTitle("Transponders (${list.size})")
                        .setMessage(if (list.isEmpty()) "No transponders" else list.take(80).joinToString("\n"))
                        .setPositiveButton("OK", null).show()
                }.onFailure { toast("TP error: ${it.message}") }
            }
        }
    }

    private fun backupChannelsDb() {
        toast("Backing up channel DB...")
        senator.getDatabaseBackup { res ->
            runOnUiThread {
                res.onSuccess { bytes ->
                    try {
                        // Write beside the target and rename over it only once the new
                        // backup is fully on disk, so a failed save keeps the old backup.
                        val dir = getExternalFilesDir(null)
                        val file = java.io.File(dir, "MSTDatabaseV1.00.sdx")
                        val tmp = java.io.File(dir, "MSTDatabaseV1.00.sdx.tmp")
                        tmp.writeBytes(bytes)
                        if (!tmp.renameTo(file)) {
                            tmp.delete()
                            throw java.io.IOException("Could not replace the previous backup")
                        }
                        AlertDialog.Builder(this).setTitle("Backup Saved")
                            .setMessage("Saved ${bytes.size} bytes to:\n${file.absolutePath}")
                            .setPositiveButton("OK", null).show()
                    } catch (e: Exception) { toast("Save failed: ${e.message}") }
                }.onFailure { toast("Backup error: ${it.message}") }
            }
        }
    }

    private fun loadChannels(force: Boolean) {
        chCountLabel.text = "Loading channels from receiver..."
        senator.loadChannelsAndSatellites(force) { res ->
            runOnUiThread {
                res.onSuccess { (channels, sats, curId) ->
                    allChannels = channels; satMap = sats; currentServiceId = curId
                    val counts = mutableMapOf<Int, Int>()
                    for (c in channels) counts[c.satIndex] = (counts[c.satIndex] ?: 0) + 1
                    val sortedSats = counts.entries.sortedByDescending { it.value }.map { it.key }
                    satIndicesOrdered = listOf(-1) + sortedSats
                    val labels = listOf("All Satellites (${channels.size})") +
                        sortedSats.map { idx -> "${sats[idx] ?: "Sat $idx"} (${counts[idx]})" }
                    satSpinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
                    updateNowPlaying()
                    focusCurrentChannel()
                }.onFailure { e -> chCountLabel.text = "Error: ${e.message} (close G-MScreen if open)" }
            }
        }
    }

    private fun updateNowPlaying() {
        val cur = allChannels.firstOrNull { it.id == currentServiceId }
        nowPlayingText.text = if (cur != null) {
            if (getRecentList().isEmpty()) pushRecent(cur.id, cur.name)
            glowForChannel(cur.name)
            "▶ ${"%04d".format(cur.num)}  ${cur.name}  (${satMap[cur.satIndex] ?: ""})"
        } else "Now Playing: --"
    }

    private val logoCache = mutableMapOf<String, android.graphics.Bitmap>()
    private val exactLogoMap: Map<String, String> by lazy {
        try {
            val txt = assets.open("logos/logo_map.json").bufferedReader().use { it.readText() }
            val obj = org.json.JSONObject(txt)
            val m = mutableMapOf<String, String>()
            val it = obj.keys()
            while (it.hasNext()) { val k = it.next(); m[k] = obj.getString(k) }
            m
        } catch (_: Exception) { emptyMap() }
    }
    private val logoRules = listOf(
        "eg_5movies.jpg" to Regex("5\\s*movies", RegexOption.IGNORE_CASE),
        "eg_mbc_masr2.jpg" to Regex("mbc\\s*masr\\s*2", RegexOption.IGNORE_CASE),
        "eg_mbc_masr.jpg" to Regex("mbc\\s*masr", RegexOption.IGNORE_CASE),
        "eg_elbalad.jpg" to Regex("sada|el\\s*balad|elbalad", RegexOption.IGNORE_CASE),
        "eg_sat7.jpg" to Regex("sat[- ]?7", RegexOption.IGNORE_CASE),
        "eg_aghapy.jpg" to Regex("aghapy", RegexOption.IGNORE_CASE),
        "eg_onsport.jpg" to Regex("on\\s*time\\s*sport|on\\s*sport|ontime", RegexOption.IGNORE_CASE),
        "eg_on.jpg" to Regex("\\bon\\s*(?:e|drama|tv|live|hd|\\+)\\b", RegexOption.IGNORE_CASE),
        "eg_dmc.jpg" to Regex("\\bdmc\\b", RegexOption.IGNORE_CASE),
        "eg_cbc" to Regex("\\bcbc\\b", RegexOption.IGNORE_CASE),
        "eg_alhayat" to Regex("al\\s*hayat|alhayat", RegexOption.IGNORE_CASE),
        "eg_alnahar" to Regex("al\\s*nahar|alnahar|nahar", RegexOption.IGNORE_CASE),
        "eg_rotana" to Regex("rotana", RegexOption.IGNORE_CASE),
        "eg_aljazeera" to Regex("jazeera", RegexOption.IGNORE_CASE),
        "eg_zee" to Regex("\\bzee\\b", RegexOption.IGNORE_CASE),
        "eg_ctv" to Regex("\\bctv\\b", RegexOption.IGNORE_CASE),
        "eg_mesat" to Regex("me\\s*sat|mesat", RegexOption.IGNORE_CASE),
        "eg_shahid" to Regex("shahid", RegexOption.IGNORE_CASE),
        "eg_maspero" to Regex("maspero|egypt\\s*tv|el\\s*masriya", RegexOption.IGNORE_CASE),
        "mbc2" to Regex("mbc\\s*2", RegexOption.IGNORE_CASE),
        "mbc_action" to Regex("mbc\\s*action", RegexOption.IGNORE_CASE),
        "mbc_drama" to Regex("mbc\\s*drama", RegexOption.IGNORE_CASE),
        "mbc_max" to Regex("mbc\\s*max", RegexOption.IGNORE_CASE),
        "mbc" to Regex("\\bmbc\\b", RegexOption.IGNORE_CASE),
        "alnahar" to Regex("nahar", RegexOption.IGNORE_CASE),
        "osn" to Regex("osn", RegexOption.IGNORE_CASE),
        "bein" to Regex("bein", RegexOption.IGNORE_CASE),
        "arena_sport" to Regex("arena", RegexOption.IGNORE_CASE),
        "canal_plus" to Regex("canal\\s*\\+|canal\\s*plus", RegexOption.IGNORE_CASE),
        "supersport" to Regex("supersport|^ss[- ]?\\d", RegexOption.IGNORE_CASE),
        "eurosport" to Regex("eurosport", RegexOption.IGNORE_CASE),
        "eleven" to Regex("eleven", RegexOption.IGNORE_CASE),
        "polsat_sport" to Regex("polsat\\s*sport", RegexOption.IGNORE_CASE),
        "sky_sport" to Regex("sky\\s*sport|\\bsky\\b", RegexOption.IGNORE_CASE),
        "dazn" to Regex("dazn", RegexOption.IGNORE_CASE),
        "ad_sport" to Regex("abu\\s*dhabi\\s*sport|ad\\s*sport", RegexOption.IGNORE_CASE),
        "dubai_sport" to Regex("dubai\\s*sport", RegexOption.IGNORE_CASE),
        "natgeo" to Regex("nat\\s*geo|national\\s*geo", RegexOption.IGNORE_CASE),
        "cnn" to Regex("\\bcnn\\b", RegexOption.IGNORE_CASE),
        "bbc" to Regex("\\bbbc\\b", RegexOption.IGNORE_CASE),
        "alarabiya" to Regex("arabiya", RegexOption.IGNORE_CASE),
        "cn" to Regex("cartoon\\s*net|\\bcn\\b", RegexOption.IGNORE_CASE),
        "hbo" to Regex("\\bhbo\\b", RegexOption.IGNORE_CASE),
        "fox" to Regex("\\bfox\\b", RegexOption.IGNORE_CASE),
        "discovery" to Regex("discovery", RegexOption.IGNORE_CASE),
        "history" to Regex("history", RegexOption.IGNORE_CASE),
        "mtv" to Regex("\\bmtv\\b", RegexOption.IGNORE_CASE),
        "tvp_sport" to Regex("tvp\\s*sport", RegexOption.IGNORE_CASE),
        "nova_sport" to Regex("nova\\s*sport", RegexOption.IGNORE_CASE),
        "sport_tv" to Regex("sport\\s*tv", RegexOption.IGNORE_CASE),
        "rai" to Regex("\\brai\\s*\\d|\\brai\\b", RegexOption.IGNORE_CASE),
        "zdf" to Regex("\\bzdf\\b", RegexOption.IGNORE_CASE),
        "rtl" to Regex("\\brtl\\b", RegexOption.IGNORE_CASE),
        "movistar" to Regex("movistar", RegexOption.IGNORE_CASE)
    )
    private val monoPalette = intArrayOf(
        Color.parseColor("#0284C7"), Color.parseColor("#7C3AED"), Color.parseColor("#059669"),
        Color.parseColor("#D97706"), Color.parseColor("#E11D48"), Color.parseColor("#4F46E5"),
        Color.parseColor("#0891B2"), Color.parseColor("#BE185D")
    )

    private fun makeChannelLogoView(name: String): View {
        val exactFile = exactLogoMap[name.lowercase()]
        val fileName = exactFile ?: logoRules.firstOrNull { (_, re) -> re.containsMatchIn(name) }?.first?.let { if (it.contains('.')) it else "$it.png" }
        if (fileName != null) {
            val bmp = logoCache.getOrPut(fileName) {
                try {
                    assets.open("logos/$fileName").use { android.graphics.BitmapFactory.decodeStream(it) }
                } catch (_: Exception) { null } ?: return@makeChannelLogoView makeMonoBadge(name)
            }
            return ImageView(this).apply {
                setImageBitmap(bmp)
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = glassCard(Color.parseColor("#18FFFFFF"), Color.TRANSPARENT, 6, 0f)
                setPadding(dp(2), dp(2), dp(2), dp(2))
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(26)).apply { marginEnd = dp(8) }
            }
        }
        return makeMonoBadge(name)
    }

    private fun makeMonoBadge(name: String): TextView {
        val words = name.replace(Regex("[^A-Za-z0-9 ]"), "").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val letters = (if (words.size >= 2) "${words[0][0]}${words[1][0]}" else name.take(2)).uppercase()
        val color = monoPalette[abs(name.hashCode()) % monoPalette.size]
        return TextView(this).apply {
            text = letters; textSize = 10.5f; setTypeface(null, Typeface.BOLD); setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = glassCard(color, Color.TRANSPARENT, 6, 0f)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(26)).apply { marginEnd = dp(8) }
        }
    }

    private fun showSignalDialog() {
        toast("Reading signal info...")
        senator.getCurrentSignal { res ->
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("Signal & Channel Info")
                    .setMessage(res.getOrElse { "Error: ${it.message}" })
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    private fun showLockSettings() {
        toast("Reading lock settings...")
        senator.getLockSettings { res ->
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("Receiver Lock Settings")
                    .setMessage(res.getOrElse { "Error: ${it.message}" })
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    private fun watchOnPhone(serviceId: String, chName: String) {
        toast("Starting stream for $chName...")
        senator.getStreamUrl(serviceId) { res ->
            runOnUiThread {
                res.onSuccess { url ->
                    if (!SecurityPolicy.isAllowedStreamUrl(url)) {
                        toast("Stream blocked: unsupported URL from receiver")
                        return@onSuccess
                    }
                    try {
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(android.net.Uri.parse(url), "video/*")
                        }
                        startActivity(Intent.createChooser(intent, "Open $chName in VLC / Player"))
                    } catch (e: Exception) {
                        toast("Install VLC or MX Player to watch")
                    }
                }.onFailure { toast("Stream error: ${it.message}") }
            }
        }
    }

    private fun showChannelEditMenu(c: ChannelItem) {
        val dlg = android.app.Dialog(this)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(Color.parseColor("#0F172A"))
                setStroke(dp(1), glassStroke)
                val r = dp(22).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
            setPadding(dp(16), dp(10), dp(16), dp(18))
        }

        // Drag handle pill
        sheet.addView(View(this).apply {
            background = glassCard(Color.parseColor("#334155"), Color.TRANSPARENT, 4, 0f)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(14)
            }
        })

        // Header: logo + name/meta + close
        val satLabel = satMap[c.satIndex]?.takeIf { it.isNotBlank() } ?: "Sat ${c.satIndex}"
        val metaText = "#${c.num}  •  $satLabel" + (if (c.hd) "  •  HD" else "") + (if (c.scramble) "  •  SCR" else "  •  FTA")
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(14))
        }
        val logo = makeChannelLogoView(c.name).apply {
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(12) }
        }
        header.addView(logo)
        header.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(this@MainActivity).apply {
                text = c.name
                textSize = 17f
                setTextColor(textLight)
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            addView(TextView(this@MainActivity).apply {
                text = metaText
                textSize = 12f
                setTextColor(textMuted)
                setPadding(0, dp(2), 0, 0)
            })
        })
        header.addView(TextView(this@MainActivity).apply {
            text = "✕"
            textSize = 15f
            setTextColor(textMuted)
            gravity = Gravity.CENTER
            background = glassCard(Color.parseColor("#1E293B"), glassStroke, 20)
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            setOnClickListener { dlg.dismiss() }
        })
        sheet.addView(header)

        fun makeActionRow(
            icon: String,
            iconTint: Int,
            iconBg: Int,
            title: String,
            subtitle: String,
            titleColor: Int = textLight,
            onClick: () -> Unit
        ): LinearLayout {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(11), dp(12), dp(11))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dlg.dismiss()
                    onClick()
                }
                addView(TextView(this@MainActivity).apply {
                    text = icon
                    textSize = 15f
                    setTextColor(iconTint)
                    gravity = Gravity.CENTER
                    background = glassCard(iconBg, Color.TRANSPARENT, 10, 0f)
                    layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(12) }
                })
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(TextView(this@MainActivity).apply {
                        text = title
                        textSize = 14.5f
                        setTextColor(titleColor)
                        setTypeface(null, Typeface.BOLD)
                    })
                    addView(TextView(this@MainActivity).apply {
                        text = subtitle
                        textSize = 11.5f
                        setTextColor(textMuted)
                    })
                })
                addView(TextView(this@MainActivity).apply {
                    text = "›"
                    textSize = 20f
                    setTextColor(Color.parseColor("#475569"))
                    setPadding(dp(6), 0, dp(2), 0)
                })
            }
        }

        // Featured stream card
        val streamCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassCard(Color.parseColor("#132A3E"), Color.parseColor("#1D4E6E"), 14)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        streamCard.addView(
            makeActionRow(
                "▶", cyan, Color.parseColor("#163A55"),
                "Watch on Phone", "Stream live over Wi-Fi (VLC / MX Player)", cyan
            ) { watchOnPhone(c.id, c.name) }
        )
        sheet.addView(streamCard)

        // Grouped actions card
        val groupCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassCard(Color.parseColor("#151F33"), glassStroke, 14)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        fun addDivider() {
            groupCard.addView(View(this).apply {
                setBackgroundColor(Color.parseColor("#1E293B"))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                    marginStart = dp(60)
                }
            })
        }

        groupCard.addView(makeActionRow(
            "★", Color.parseColor("#FACC15"), Color.parseColor("#2A2618"),
            "Pin / Unpin", "Quick access at top of Channels tab"
        ) { togglePin(c) })
        addDivider()

        groupCard.addView(makeActionRow(
            "✎", purple, Color.parseColor("#231D38"),
            "Rename on Receiver", "Change channel name live"
        ) {
            val inp = EditText(this).apply { setText(c.name) }
            AlertDialog.Builder(this).setTitle("Rename Channel").setView(inp)
                .setPositiveButton("Save") { _, _ ->
                    val nn = inp.text.toString().trim()
                    if (nn.isNotEmpty()) senator.renameChannel(c.id, nn) { r ->
                        runOnUiThread {
                            toast(if (r.isSuccess) "Renamed to $nn" else "Error: ${r.exceptionOrNull()?.message}")
                            if (r.isSuccess) loadChannels(true)
                        }
                    }
                }.setNegativeButton("Cancel", null).show()
        })
        addDivider()

        groupCard.addView(makeActionRow(
            "↕", greenOn, Color.parseColor("#142C22"),
            "Move on Receiver", "Top, current position, or channel #"
        ) {
            val moveOpts = arrayOf("Move to Top (#1)", "Move to Current Channel", "Enter Channel #")
            AlertDialog.Builder(this).setTitle("Move ${c.name}").setItems(moveOpts) { _, m ->
                when (m) {
                    0 -> {
                        val first = allChannels.minByOrNull { it.num } ?: return@setItems
                        senator.moveChannel(c.id, first.id) { r ->
                            runOnUiThread {
                                toast(if (r.isSuccess) "Moved to #1" else "Error: ${r.exceptionOrNull()?.message}")
                                if (r.isSuccess) loadChannels(true)
                            }
                        }
                    }
                    1 -> {
                        val curId = currentServiceId ?: return@setItems
                        senator.moveChannel(c.id, curId) { r ->
                            runOnUiThread {
                                toast(if (r.isSuccess) "Moved to current position" else "Error: ${r.exceptionOrNull()?.message}")
                                if (r.isSuccess) loadChannels(true)
                            }
                        }
                    }
                    2 -> {
                        val inp = EditText(this).apply { hint = "Target channel # (All Satellites)" }
                        AlertDialog.Builder(this).setTitle("Move Channel").setView(inp)
                            .setPositiveButton("Move") { _, _ ->
                                val targetNum = inp.text.toString().trim().toIntOrNull()
                                val target = allChannels.firstOrNull { it.num == targetNum }
                                if (target == null) { toast("Channel # not found"); return@setPositiveButton }
                                senator.moveChannel(c.id, target.id) { r ->
                                    runOnUiThread {
                                        toast(if (r.isSuccess) "Moved to #$targetNum" else "Error: ${r.exceptionOrNull()?.message}")
                                        if (r.isSuccess) loadChannels(true)
                                    }
                                }
                            }.setNegativeButton("Cancel", null).show()
                    }
                }
            }.show()
        })
        addDivider()

        groupCard.addView(makeActionRow(
            "♥", Color.parseColor("#F472B6"), Color.parseColor("#2E1928"),
            "Add to Receiver Fav", "Assign to one of the receiver groups"
        ) {
            senator.getFavGroupNames { fgRes ->
                runOnUiThread {
                    if (fgRes.isFailure) {
                        toast("Fav groups error: ${fgRes.exceptionOrNull()?.message}")
                        return@runOnUiThread
                    }
                    val groups = fgRes.getOrDefault(emptyList()).ifEmpty {
                        (1..8).map { "Fav $it" }
                    }.toTypedArray()
                    AlertDialog.Builder(this).setTitle("Add to Favorite Group").setItems(groups) { _, idx ->
                        senator.favoriteChannel(c.id, (idx + 1).toString()) { r ->
                            runOnUiThread {
                                toast(if (r.isSuccess) "Added to ${groups[idx]}" else "Error: ${r.exceptionOrNull()?.message}")
                                if (r.isSuccess) loadChannels(true)
                            }
                        }
                    }.show()
                }
            }
        })
        addDivider()

        groupCard.addView(makeActionRow(
            "🔒", Color.parseColor("#F59E0B"), Color.parseColor("#2B2316"),
            "Lock / Unlock", "Toggle parental lock with PIN"
        ) {
            val inp = EditText(this).apply {
                hint = "Receiver PIN"
                inputType = android.text.InputType.TYPE_CLASS_NUMBER or
                    android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            }
            AlertDialog.Builder(this).setTitle("Lock / Unlock Channel").setView(inp)
                .setPositiveButton("Toggle Lock") { _, _ ->
                    val pin = inp.text.toString().trim()
                    if (pin.isEmpty()) { toast("Enter the receiver PIN"); return@setPositiveButton }
                    senator.toggleLockChannel(c.id, pin) { r ->
                        runOnUiThread {
                            toast(if (r.isSuccess) "Lock toggled" else "Error: ${r.exceptionOrNull()?.message}")
                        }
                    }
                }.setNegativeButton("Cancel", null).show()
        })
        sheet.addView(groupCard)

        // Separate destructive delete card
        val delCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = glassCard(Color.parseColor("#261519"), Color.parseColor("#4C1D24"), 14)
        }
        delCard.addView(makeActionRow(
            "🗑", redGlow, Color.parseColor("#3B191E"),
            "Delete from Receiver", "Remove permanently from receiver list", redGlow
        ) {
            AlertDialog.Builder(this)
                .setTitle("Delete Channel?")
                .setMessage("Delete \"${c.name}\" from receiver?")
                .setPositiveButton("Delete") { _, _ ->
                    senator.deleteChannel(c.id) { r ->
                        runOnUiThread {
                            toast(if (r.isSuccess) "Deleted ${c.name}" else "Error: ${r.exceptionOrNull()?.message}")
                            if (r.isSuccess) loadChannels(true)
                        }
                    }
                }.setNegativeButton("Cancel", null).show()
        })
        sheet.addView(delCard)

        dlg.setContentView(sheet, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        dlg.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setDimAmount(0.65f)
        }
        dlg.show()
    }

    private fun renderChannels() {
        if (allChannels.isEmpty()) return
        val satPos = satSpinner.selectedItemPosition
        val selectedSat = if (satPos in satIndicesOrdered.indices) satIndicesOrdered[satPos] else -1
        val q = chSearch.text.toString().trim().lowercase()

        var list = allChannels.filter { c ->
            if (selectedSat != -1 && c.satIndex != selectedSat) return@filter false
            if (chFilterMode == "hd" && !c.hd) return@filter false
            if (chFilterMode == "free" && c.scramble) return@filter false
            if (chFilterMode == "fav" && c.favBit == 0) return@filter false
            if (q.isNotEmpty() && !c.name.lowercase().contains(q) && !c.num.toString().contains(q)) return@filter false
            true
        }
        list = if (chFilterMode == "az") list.sortedBy { it.name.lowercase() } else list.sortedBy { it.num }

        chCountLabel.text = "Showing ${minOf(list.size, displayLimit)} of ${list.size} channels (long-press to pin)"
        chListContainer.removeAllViews()
        renderRecent()
        renderPinned()

        val perSatNum = mutableMapOf<String, Int>()
        if (selectedSat != -1) {
            allChannels.filter { it.satIndex == selectedSat }.sortedBy { it.num }
                .forEachIndexed { idx, ch -> perSatNum[ch.id] = idx + 1 }
        }

        if (pendingScrollToCurrent) {
            val curPosInList = list.indexOfFirst { it.id == currentServiceId }
            if (curPosInList >= displayLimit) displayLimit = curPosInList + 20
        }

        var liveRowRef: View? = null
        for (c in list.take(displayLimit)) {
            val shownNum = if (selectedSat != -1) (perSatNum[c.id] ?: c.num) else c.num
            val isCur = c.id == currentServiceId
            val meta = buildString {
                if (c.hd) append("HD • ")
                append(if (c.scramble) "🔒" else "FTA")
                if (c.epg) append(" • EPG")
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                val bgShape = GradientDrawable().apply {
                    setColor(if (isCur) Color.parseColor("#0F3D5E") else btnDark)
                    cornerRadius = dp(12).toFloat()
                    if (isCur) setStroke(dp(2), cyan)
                }
                background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#44FFFFFF")), bgShape, null)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = dp(6)
                }
                addView(makeChannelLogoView(c.name))
                addView(TextView(this@MainActivity).apply {
                    text = if (isCur) "▶ ${"%04d".format(shownNum)}" else "%04d".format(shownNum)
                    textSize = 13f; setTextColor(if (isCur) Color.WHITE else cyan)
                    setTypeface(null, Typeface.BOLD); setPadding(0, 0, dp(10), 0)
                })
                val col = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(this@MainActivity).apply {
                    text = c.name; textSize = if (isCur) 14.5f else 13.5f
                    setTextColor(if (isCur) cyan else textLight)
                    if (isCur) setTypeface(null, Typeface.BOLD)
                })
                col.addView(TextView(this@MainActivity).apply {
                    text = satMap[c.satIndex] ?: ""; textSize = 11f; setTextColor(textMuted)
                })
                addView(col)
                addView(TextView(this@MainActivity).apply { text = meta; textSize = 11f; setTextColor(textMuted) })
                setOnClickListener {
                    tapFx(it); toast("Switching to ${c.name}")
                    senator.switchChannel(c.id) { res ->
                        runOnUiThread {
                            if (res.isSuccess) { currentServiceId = c.id; pushRecent(c.id, c.name); updateNowPlaying(); renderChannels() }
                            else toastErrorThrottled("Zap failed: ${res.exceptionOrNull()?.message}")
                        }
                    }
                }
                setOnLongClickListener {
                    it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    showChannelEditMenu(c); true
                }
            }
            if (isCur) liveRowRef = row
            chListContainer.addView(row)
        }
        if (pendingScrollToCurrent && liveRowRef != null) {
            pendingScrollToCurrent = false
            val targetView = liveRowRef
            mainScroll.post {
                val rect = android.graphics.Rect()
                targetView.getDrawingRect(rect)
                try {
                    (mainScroll.getChildAt(0) as? ViewGroup)?.offsetDescendantRectToMyCoords(targetView, rect)
                    mainScroll.smoothScrollTo(0, (rect.top - dp(120)).coerceAtLeast(0))
                } catch (_: Exception) {}
            }
        }
        showMoreBtn.visibility = if (list.size > displayLimit) View.VISIBLE else View.GONE
        showMoreBtn.text = "Show More (${list.size - displayLimit} left)"
    }

    private fun updateStatusDot() {
        val color = when {
            tvOnline && senOnline -> greenOn
            tvOnline || senOnline -> Color.parseColor("#F59E0B")
            else -> redGlow
        }
        statusDot.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) }
        statusTitleText.text = when {
            tvOnline && senOnline -> "Connected"
            tvOnline -> "TV Online • Receiver Off"
            senOnline -> "Receiver Online • TV Off"
            else -> "Offline"
        }
    }

    private fun refreshStatus() {
        tv.fetchMacIfMissing()
        tv.getVolume { res ->
            runOnUiThread {
                tvOnline = res.isSuccess
                res.onSuccess { v -> tvVolLabel.text = "TV Volume: $v"; tvVolSeek.progress = v }
                res.onFailure { tvVolLabel.text = "TV Volume: --" }
                updateStatusDot()
            }
        }
        senator.getInfo { res ->
            runOnUiThread {
                senOnline = res.isSuccess
                statusPillText.text = res.fold(
                    onSuccess = { "TV & Senator ($it)" },
                    onFailure = { "TV & Senator" }
                )
                updateStatusDot()
            }
        }
    }

    /**
     * Fast parallel discovery. The saved addresses are probed from the first moment while
     * SSDP runs beside them; every candidate is verified on the device's real port (plus
     * Samsung identity for the TV) in parallel, and each device is reported the moment it
     * is confirmed. Discovery ends as soon as both devices resolve — no fixed wait — and
     * only a device that never answers costs the full deadline.
     *
     * Timeouts are sized for a LAN, where a live device answers in tens of milliseconds:
     * TV probe 400ms connect / 600ms read, receiver probe 400ms connect. The overall
     * deadline is 4s, which bounds the "one device is off" case; SSDP is re-sent at
     * 0/400/1200ms so a single lost or filtered reply no longer fails discovery.
     */
    private fun autoDiscoverIps() {
        toast("Scanning network...")
        val savedTvIp = tv.ip
        val savedSenIp = senator.ip
        val session = DiscoverySession(savedTvIp, savedSenIp)
        Thread {
            val pool = Executors.newFixedThreadPool(8)
            val probed = ConcurrentHashMap.newKeySet<String>()
            val finished = AtomicBoolean(false)
            val reported = ConcurrentHashMap.newKeySet<DeviceKind>()
            var ssdpSocket: java.net.DatagramSocket? = null

            fun probe(kind: DeviceKind, host: String): Boolean = when (kind) {
                DeviceKind.TV -> probeTvApi(host)
                DeviceKind.RECEIVER -> probeSenatorPort(host)
            }

            fun reportResolved(kind: DeviceKind) {
                if (!reported.add(kind)) return
                val res = session.resolution(kind)
                val host = res.resolvedHost ?: return
                runOnUiThread {
                    when (kind) {
                        DeviceKind.TV -> {
                            if (tv.ip != host) {
                                tv.ip = host
                                if (::tvIpInput.isInitialized) tvIpInput.setText(host)
                            }
                            tvOnline = true
                            toast(if (res.keptSaved) "TV: $host" else "TV found: $host")
                        }
                        DeviceKind.RECEIVER -> {
                            if (senator.ip != host) {
                                senator.ip = host
                                if (::senIpInput.isInitialized) senIpInput.setText(host)
                            }
                            senOnline = true
                            toast(if (res.keptSaved) "Receiver: $host" else "Receiver found: $host")
                        }
                    }
                    updateStatusDot()
                }
                if (session.isComplete) {
                    // Unblock the SSDP receive loop so the search thread ends now.
                    try { ssdpSocket?.close() } catch (_: Exception) {}
                }
            }

            fun submitSavedProbe(kind: DeviceKind, host: String) {
                pool.execute {
                    val alive = probe(kind, host)
                    val before = session.resolution(kind).isResolved
                    session.resolution(kind).onSavedProbe(alive)
                    if (!before && session.resolution(kind).isResolved) reportResolved(kind)
                }
            }

            fun submitCandidate(kind: DeviceKind, host: String) {
                if (session.resolution(kind).isResolved) return
                if (!probed.add("$kind:$host")) return
                pool.execute {
                    if (session.resolution(kind).isResolved) return@execute
                    if (probe(kind, host)) {
                        val before = session.resolution(kind).isResolved
                        session.resolution(kind).onCandidateConfirmed(host)
                        if (!before && session.resolution(kind).isResolved) reportResolved(kind)
                    }
                }
            }

            // Saved addresses first, in parallel with everything else: when they still
            // work (the normal case) both resolve in one probe round-trip.
            submitSavedProbe(DeviceKind.TV, savedTvIp)
            submitSavedProbe(DeviceKind.RECEIVER, savedSenIp)

            var multicastLock: WifiManager.MulticastLock? = null
            try {
                val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifi?.createMulticastLock("smartremote-discovery")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
                val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\n" +
                    "MAN: \"ssdp:discover\"\r\nMX: 1\r\nST: ssdp:all\r\n\r\n").toByteArray()
                val target = java.net.InetAddress.getByName("239.255.255.250")
                java.net.DatagramSocket().use { sock ->
                    ssdpSocket = sock
                    sock.soTimeout = 200
                    sock.broadcast = true
                    val startedAt = System.currentTimeMillis()
                    val deadline = startedAt + 4_000
                    val resendAt = longArrayOf(0, 400, 1_200)
                    var sends = 0
                    val buf = ByteArray(2048)
                    while (!session.isComplete && System.currentTimeMillis() < deadline) {
                        val elapsed = System.currentTimeMillis() - startedAt
                        if (sends < resendAt.size && elapsed >= resendAt[sends]) {
                            try {
                                sock.send(java.net.DatagramPacket(msg, msg.size, target, 1900))
                            } catch (_: Exception) {}
                            sends++
                        }
                        try {
                            val pkt = java.net.DatagramPacket(buf, buf.size)
                            sock.receive(pkt)
                            val txt = String(pkt.data, 0, pkt.length)
                            val host = pkt.address.hostAddress ?: continue
                            // Classification only narrows probes; the port/identity
                            // verification in probe() is still what accepts a device.
                            for (kind in classifySsdpResponse(txt)) {
                                submitCandidate(kind, host)
                            }
                        } catch (_: java.net.SocketTimeoutException) {
                            // Loop re-checks completion, resends, and the deadline.
                        } catch (_: Exception) {
                            break
                        }
                    }
                }
            } catch (_: Exception) {
                // SSDP unavailable: saved-address probes above may still have resolved.
            } finally {
                ssdpSocket = null
                try {
                    if (multicastLock?.isHeld == true) multicastLock.release()
                } catch (_: Exception) {}
            }

            // Wait briefly for in-flight probes that started before the deadline, so a
            // confirmation already on the wire is not thrown away.
            pool.shutdown()
            try {
                pool.awaitTermination(1, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {}
            pool.shutdownNow()

            if (finished.compareAndSet(false, true)) {
                val missing = session.unresolvedKinds()
                runOnUiThread {
                    if (missing.isNotEmpty()) {
                        val names = missing.joinToString(" • ") {
                            if (it == DeviceKind.TV) "TV: not found" else "Receiver: not found"
                        }
                        toast(names)
                    }
                    refreshStatus()
                }
            }
        }.start()
    }

    /** A Samsung TV answers its REST API on 8001 and names itself in the device block. */
    private fun probeTvApi(host: String): Boolean {
        if (!SecurityPolicy.isPrivateLanHost(host)) return false
        return try {
            val conn = java.net.URL("http://$host:8001/api/v2/").openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 400
            conn.readTimeout = 600
            conn.requestMethod = "GET"
            val body = try {
                conn.inputStream.bufferedReader().use { it.readText() }
            } finally {
                conn.disconnect()
            }
            val dev = org.json.JSONObject(body).optJSONObject("device") ?: return false
            dev.optString("type", "").contains("Samsung", true) ||
                dev.optString("manufacturer", "").contains("Samsung", true)
        } catch (_: Exception) {
            false
        }
    }

    /** The receiver listens on TCP 20000, so a completed connect is the only proof it is one. */
    private fun probeSenatorPort(host: String): Boolean {
        return try {
            java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, 20000), 400); true }
        } catch (_: Exception) {
            false
        }
    }

    override fun onResume() {
        super.onResume()
        updateAccelListener()
        refreshSleepLabel()
    }

    override fun onPause() {
        super.onPause()
        airMouseActive = false
        sensorManager?.unregisterListener(this)
    }

    private fun updateGyroListener() {
        val sm = sensorManager ?: return
        gyroSensor?.let { gs ->
            sm.unregisterListener(this, gs)
            if (airMouseActive) sm.registerListener(this, gs, SensorManager.SENSOR_DELAY_GAME)
        }
    }

    private fun updateAccelListener() {
        val sm = sensorManager ?: return
        accelSensor?.let { sm.unregisterListener(this, it) }
        if (prefs.getBoolean("shake_mute_enabled", false)) {
            accelSensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
            if (!airMouseActive) return
            val now = System.currentTimeMillis()
            if (now - lastAirMouseAt < 25L) return
            val pitchRate = event.values[0] // up/down
            val yawRate = event.values[2]   // left/right
            val dx = (-yawRate * 28f).toInt()
            val dy = (-pitchRate * 28f).toInt()
            if (abs(dx) > 1 || abs(dy) > 1) {
                lastAirMouseAt = now
                tv.sendMouseMove(dx, dy)
            }
            return
        }
        if (!prefs.getBoolean("shake_mute_enabled", false)) return
        val x = event.values[0]; val y = event.values[1]; val z = event.values[2]
        val now = System.currentTimeMillis()
        val g = kotlin.math.sqrt((x * x + y * y + z * z).toDouble())
        if (g > 19.0 && now - lastMuteTriggerAt > 2500L) {
            lastMuteTriggerAt = now
            sendTvKey("KEY_MUTE")
            toast("Shake → TV Mute")
        }
    }

    private fun applyKeepScreenOn(enabled: Boolean) {
        if (enabled) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun sendTvKey(k: String) {
        tv.sendKey(k) { res ->
            runOnUiThread {
                if (res.isFailure) toastErrorThrottled("TV Error: ${res.exceptionOrNull()?.message}")
            }
        }
    }

    private fun applyAmbientGlow(color: Int) {
        if (isClassic) return
        tvWheelView?.setAccentColor(color)
        senWheelView?.setAccentColor(color)
        if (::statusPillBox.isInitialized) {
            statusPillBox.background = glassCard(Color.parseColor("#14283D"), color, 18, 1.5f)
        }
    }

    private fun dominantColorFromBitmap(bmp: android.graphics.Bitmap): Int {
        val hsv = FloatArray(3)
        var bestScore = -1f
        var bestColor = cyan
        val sx = (bmp.width / 8).coerceAtLeast(1)
        val sy = (bmp.height / 8).coerceAtLeast(1)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val px = bmp.getPixel(x, y)
                if (Color.alpha(px) > 160) {
                    Color.colorToHSV(px, hsv)
                    val score = hsv[1] * (if (hsv[2] in 0.25f..0.95f) 1f else 0.2f)
                    if (hsv[1] > 0.25f && score > bestScore) {
                        bestScore = score
                        bestColor = Color.rgb(Color.red(px), Color.green(px), Color.blue(px))
                    }
                }
                x += sx
            }
            y += sy
        }
        return bestColor
    }

    private fun glowForChannel(name: String) {
        val exactFile = exactLogoMap[name.lowercase()]
        val fileName = exactFile ?: logoRules.firstOrNull { (_, re) -> re.containsMatchIn(name) }?.first?.let { if (it.contains('.')) it else "$it.png" }
        val bmp = if (fileName != null) logoCache[fileName] else null
        applyAmbientGlow(if (bmp != null) dominantColorFromBitmap(bmp) else cyan)
    }

    private fun launchTvApp(id: String, name: String) {
        toast("Opening $name...")
        val glow = when {
            name.contains("Netflix", true) -> Color.parseColor("#E50914")
            name.contains("YouTube", true) -> Color.parseColor("#FF0000")
            name.contains("Shahid", true) -> Color.parseColor("#10B981")
            name.contains("Prime", true) -> Color.parseColor("#00A8E1")
            else -> cyan
        }
        applyAmbientGlow(glow)
        tv.launchApp(id) { res -> runOnUiThread { if (res.isFailure) toast("Error: ${res.exceptionOrNull()?.message}") } }
    }

    private fun sendSenKey(k: String) {
        senator.sendKey(k) { res ->
            runOnUiThread {
                if (res.isFailure) toastErrorThrottled("Receiver Error: ${res.exceptionOrNull()?.message}")
            }
        }
    }

    private fun tapFx(v: View) {
        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(60).withEndAction {
            v.animate().scaleX(1f).scaleY(1f).setDuration(100).start()
        }.start()
    }

    private fun glassCard(fill: Int, stroke: Int, radiusDp: Int, strokeDp: Float = 1f) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeDp > 0) setStroke((strokeDp * resources.displayMetrics.density).toInt(), stroke)
    }

    private fun makeCard() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = glassCard(glassBg, glassStroke, 20)
        setPadding(dp(14), dp(14), dp(14), dp(14))
    }

    private fun makeMacroCard(title: String, sub: String, glow: Int, onClick: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33FFFFFF")), glassCard(glassBg, glow, 14, 1.4f), null)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            addView(TextView(this@MainActivity).apply { text = title; textSize = 12.5f; setTypeface(null, Typeface.BOLD); setTextColor(textLight) })
            addView(TextView(this@MainActivity).apply { text = sub; textSize = 10f; setTextColor(textMuted); setPadding(0, dp(3), 0, 0) })
            setOnClickListener { tapFx(it); onClick() }
        }

    private fun makePillBtn(label: String, active: Boolean) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 12.5f
        layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f)
        stylePillBtn(this, active)
    }

    private fun stylePillBtn(btn: Button, active: Boolean) {
        btn.background = glassCard(if (active) Color.parseColor("#1D3D5C") else Color.TRANSPARENT, if (active) cyan else Color.TRANSPARENT, 16, 1.2f)
        btn.setTextColor(if (active) cyan else textMuted)
    }

    private fun makeSmallPill(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 11f
        setTextColor(textLight)
        setPadding(dp(14), 0, dp(14), 0)
        background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#44FFFFFF")), glassCard(glassBg, glassStroke, 18), null)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34))
        setOnClickListener { tapFx(it); onClick() }
    }

    private fun makeRoundBtn(label: String, strokeColor: Int, sizePx: Int, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; textSize = 15f
        setTextColor(textLight)
        val gd = GradientDrawable().apply {
            shape = if (isClassic) GradientDrawable.RECTANGLE else GradientDrawable.OVAL
            if (isClassic) cornerRadius = dp(12).toFloat()
            setColor(btnDark)
            setStroke(dp(1.5f.toInt().coerceAtLeast(1)), if (isClassic) glassStroke else strokeColor)
        }
        background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#4438BDF8")), gd, null)
        layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
        setPadding(0, 0, 0, 0)
        setOnClickListener { tapFx(it); onClick() }
    }

    private fun makeRow(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        views.forEachIndexed { idx, v ->
            val lp = LinearLayout.LayoutParams(0, dp(46), 1f)
            if (idx < views.size - 1) lp.marginEnd = dp(8)
            v.layoutParams = lp
            addView(v)
        }
    }

    private fun makeAppRow(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        views.forEachIndexed { idx, v ->
            val lp = LinearLayout.LayoutParams(0, dp(66), 1f)
            if (idx < views.size - 1) lp.marginEnd = dp(8)
            v.layoutParams = lp
            addView(v)
        }
    }

    private fun makeAppBtn(label: String, iconRes: Int, onClick: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#44FFFFFF")), glassCard(btnDark, glassStroke, 12), null)
            isClickable = true; isFocusable = true
            addView(ImageView(this@MainActivity).apply {
                setImageResource(iconRes)
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(24)).apply { bottomMargin = dp(4) }
            })
            addView(TextView(this@MainActivity).apply {
                text = label; textSize = 11.5f; setTextColor(textLight); gravity = Gravity.CENTER
                setTypeface(null, Typeface.BOLD)
            })
            setOnClickListener { tapFx(it); onClick() }
        }

    private fun makeButton(label: String, bg: Int, fg: Int): Button = Button(this).apply {
        text = label; isAllCaps = false; textSize = 12.5f
        setPadding(dp(6), 0, dp(6), 0)
        layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f)
        styleBtn(this, bg, fg)
    }

    private fun makeActionBtn(label: String, bg: Int, fg: Int, onClick: () -> Unit): Button =
        makeButton(label, bg, fg).apply { setOnClickListener { tapFx(it); onClick() } }

    private fun styleBtn(btn: Button, bg: Int, fg: Int) {
        btn.background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#44FFFFFF")), glassCard(bg, glassStroke, 12), null)
        btn.setTextColor(fg)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private var lastErrorToastMsg: String? = null
    private var lastErrorToastAt = 0L

    /**
     * One toast per failure episode: rapid presses that all fail (or a queued batch failing
     * together) show the message once instead of stacking identical toasts for seconds.
     */
    private fun toastErrorThrottled(msg: String) {
        val now = System.currentTimeMillis()
        if (msg == lastErrorToastMsg && now - lastErrorToastAt < 4_000L) return
        lastErrorToastMsg = msg
        lastErrorToastAt = now
        toast(msg)
    }
}
