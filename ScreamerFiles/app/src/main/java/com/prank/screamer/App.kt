package com.prank.screamer

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.*
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.InputType
import android.view.*
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.database.*
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

object Config {
    const val DEFAULT_FIREBASE_URL = "https://ТВОЙ-ПРОЕКТ-default-rtdb.firebaseio.com"

    private const val PREFS = "screamer_prefs"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_ROOM = "room_code"
    private const val KEY_NAME = "user_name"
    private const val KEY_ROLE = "user_role"
    private const val KEY_VOLUME = "volume_percent"
    private const val KEY_DURATION = "duration_sec"
    private const val KEY_FB_URL = "firebase_url"

    const val ROLE_HUNTER = "HUNTER"
    const val ROLE_RABBIT = "RABBIT"

    fun getUserId(ctx: Context): String {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        var id = prefs.getString(KEY_USER_ID, null)
        if (id.isNullOrBlank()) {
            id = "u_" + UUID.randomUUID().toString().replace("-", "").take(12)
            prefs.edit().putString(KEY_USER_ID, id).apply()
        }
        return id
    }

    fun getRoomCode(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ROOM, "666") ?: "666"
    fun setRoomCode(ctx: Context, code: String) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ROOM, code).apply()

    fun getUserName(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_NAME, "") ?: ""
    fun setUserName(ctx: Context, name: String) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_NAME, name).apply()

    fun getRole(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ROLE, ROLE_HUNTER) ?: ROLE_HUNTER
    fun setRole(ctx: Context, role: String) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ROLE, role).apply()

    fun getVolumePercent(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_VOLUME, 75)
    fun setVolumePercent(ctx: Context, vol: Int) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_VOLUME, vol.coerceIn(0, 100)).apply()

    fun getDurationSeconds(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_DURATION, 3)
    fun setDurationSeconds(ctx: Context, sec: Int) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_DURATION, sec.coerceIn(1, 10)).apply()

    fun getFirebaseUrl(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_FB_URL, DEFAULT_FIREBASE_URL) ?: DEFAULT_FIREBASE_URL
    fun setFirebaseUrl(ctx: Context, url: String) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_FB_URL, url.trim().trimEnd('/')).apply()
}

data class RoomUser(val userId: String, val name: String, val role: String, val online: Boolean)

class FirebaseManager(private val context: Context, rawUrl: String) {
    private val dbUrl = rawUrl.trim().trimEnd('/')
    private val database: FirebaseDatabase
    private var connectedRef: DatabaseReference? = null
    private var connectedListener: ValueEventListener? = null
    private var usersRef: DatabaseReference? = null
    private var usersListener: ValueEventListener? = null
    private var cmdRef: DatabaseReference? = null
    private var cmdListener: ValueEventListener? = null
    private var currentUserRef: DatabaseReference? = null

    init {
        val appName = "screamer_${dbUrl.hashCode()}"
        val app = FirebaseApp.getApps(context).firstOrNull { it.name == appName } ?: run {
            val options = FirebaseOptions.Builder()
                .setApplicationId("1:100000000000:android:1000000000000000")
                .setApiKey("AIzaSyDummyKeyForRtdb123456789012345678")
                .setProjectId("screamer-prank")
                .setDatabaseUrl(dbUrl)
                .build()
            FirebaseApp.initializeApp(context.applicationContext, options, appName)
        }
        database = FirebaseDatabase.getInstance(app)
    }

    private fun safeRoom(roomCode: String) =
        roomCode.trim().lowercase().replace(Regex("[.#$\\[\\]/\\s]+"), "_").ifBlank { "default" }

    fun connectUser(roomCode: String, userId: String, name: String, role: String, onConnectionChanged: (Boolean) -> Unit) {
        disconnectPresence()
        val room = safeRoom(roomCode)
        val userRef = database.getReference("rooms/$room/users/$userId")
        currentUserRef = userRef
        val cRef = database.getReference(".info/connected")
        connectedRef = cRef
        val cListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val connected = snapshot.getValue(Boolean::class.java) == true
                if (connected) {
                    userRef.child("online").onDisconnect().setValue(false)
                    userRef.updateChildren(mapOf("name" to name, "role" to role, "online" to true, "lastSeen" to ServerValue.TIMESTAMP))
                }
                onConnectionChanged(connected)
            }
            override fun onCancelled(error: DatabaseError) = onConnectionChanged(false)
        }
        connectedListener = cListener
        cRef.addValueEventListener(cListener)
    }

    fun observeRabbits(roomCode: String, onUpdate: (List<RoomUser>) -> Unit) {
        usersListener?.let { usersRef?.removeEventListener(it) }
        val ref = database.getReference("rooms/${safeRoom(roomCode)}/users")
        usersRef = ref
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val list = mutableListOf<RoomUser>()
                for (child in snapshot.children) {
                    val uid = child.key ?: continue
                    val role = child.child("role").getValue(String::class.java) ?: continue
                    if (role == Config.ROLE_RABBIT) {
                        val name = child.child("name").getValue(String::class.java) ?: "Безымянный"
                        val online = child.child("online").getValue(Boolean::class.java) == true
                        list.add(RoomUser(uid, name, role, online))
                    }
                }
                list.sortWith(compareByDescending<RoomUser> { it.online }.thenBy { it.name })
                onUpdate(list)
            }
            override fun onCancelled(error: DatabaseError) {}
        }
        usersListener = listener
        ref.addValueEventListener(listener)
    }

    fun sendScreamer(roomCode: String, targetUserId: String, screamerId: Int, senderName: String, onComplete: (Boolean, String) -> Unit) {
        val ref = database.getReference("rooms/${safeRoom(roomCode)}/commands/$targetUserId")
        ref.setValue(mapOf("screamerId" to screamerId, "senderName" to senderName, "timestamp" to System.currentTimeMillis()))
            .addOnSuccessListener { onComplete(true, "Скример отправлен!") }
            .addOnFailureListener { e -> onComplete(false, e.message ?: "Ошибка отправки") }
    }

    fun observeCommands(roomCode: String, myUserId: String, onCommand: (Int, String) -> Unit) {
        cmdListener?.let { cmdRef?.removeEventListener(it) }
        val ref = database.getReference("rooms/${safeRoom(roomCode)}/commands/$myUserId")
        cmdRef = ref
        var initialized = false
        var lastTimestamp = 0L
        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val ts = snapshot.child("timestamp").getValue(Long::class.java) ?: 0L
                if (!initialized) {
                    initialized = true
                    lastTimestamp = ts
                    return
                }
                if (ts > 0L && ts != lastTimestamp) {
                    lastTimestamp = ts
                    val id = snapshot.child("screamerId").getValue(Int::class.java) ?: 0
                    val sender = snapshot.child("senderName").getValue(String::class.java) ?: "Охотник"
                    onCommand(id, sender)
                }
            }
            override fun onCancelled(error: DatabaseError) {}
        }
        cmdListener = listener
        ref.addValueEventListener(listener)
    }

    private fun disconnectPresence() {
        connectedListener?.let { connectedRef?.removeEventListener(it) }
        connectedListener = null
        currentUserRef?.child("online")?.setValue(false)
        currentUserRef = null
    }

    fun shutdown() {
        disconnectPresence()
        usersListener?.let { usersRef?.removeEventListener(it) }
        usersListener = null
        cmdListener?.let { cmdRef?.removeEventListener(it) }
        cmdListener = null
    }
}

class SoundSynthesizer {
    private val isPlaying = AtomicBoolean(false)
    private var playThread: Thread? = null

    fun start(screamerId: Int) {
        stop()
        isPlaying.set(true)
        playThread = Thread {
            val sr = 22050
            val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val bufSamples = maxOf(minBuf / 2, 2048)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(bufSamples * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            try {
                track.play()
                val buf = ShortArray(bufSamples)
                var idx = 0L
                while (isPlaying.get()) {
                    for (i in buf.indices) {
                        val t = idx.toDouble() / sr
                        val raw = sample(screamerId, t)
                        buf[i] = ((raw * 1.8).coerceIn(-1.0, 1.0) * Short.MAX_VALUE).toInt().toShort()
                        idx++
                    }
                    if (isPlaying.get()) track.write(buf, 0, buf.size)
                }
            } catch (_: Exception) {
            } finally {
                try { track.stop(); track.release() } catch (_: Exception) {}
            }
        }.apply { isDaemon = true; start() }
    }

    private fun sample(type: Int, t: Double): Double {
        val noise = Random.nextDouble(-1.0, 1.0)
        return when (type) {
            0 -> {
                val sweep = 1100.0 + 700.0 * sin(2.0 * PI * 14.0 * t)
                val s1 = if (sin(2.0 * PI * sweep * t) > 0) 1.0 else -1.0
                0.45 * s1 + 0.35 * sin(2.0 * PI * sweep * 1.43 * t) + 0.45 * noise
            }
            1 -> {
                val shriek = sin(2.0 * PI * 2350.0 * t) + sin(2.0 * PI * 2490.0 * t)
                val gate = if (sin(2.0 * PI * 22.0 * t) > -0.6) 1.0 else 0.2
                (0.55 * shriek + 0.35 * noise) * gate
            }
            2 -> {
                val f = when ((t * 30).toInt() % 4) { 0 -> 180.0; 1 -> 1950.0; 2 -> 740.0; else -> 2900.0 }
                0.6 * (if (sin(2.0 * PI * f * t) > 0) 0.8 else -0.8) + 0.5 * noise
            }
            3 -> if (t < 0.18) sin(2.0 * PI * 68.0 * t) * 1.2 + 0.2 * noise
            else 0.45 * (sin(2.0 * PI * 720.0 * t) + sin(2.0 * PI * 1480.0 * t) + sin(2.0 * PI * 2600.0 * t)) + 0.45 * noise
            else -> {
                val f = 600.0 + 1300.0 * (0.5 + 0.5 * sin(2.0 * PI * 9.5 * t))
                0.65 * (if (sin(2.0 * PI * f * t) > 0) 0.85 else -0.85) + 0.4 * noise
            }
        }
    }

    fun stop() {
        isPlaying.set(false)
        playThread?.interrupt()
        playThread = null
    }
}

class ScreamerView(context: Context, private val screamerType: Int) : FrameLayout(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val teethPath = Path()
    private var frameCount = 0

    init {
        setWillNotDraw(false)
        isFocusable = true
        isFocusableInTouchMode = true
        requestFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent?) = true

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        frameCount++
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val bg = when (screamerType) {
            0 -> if (frameCount % 3 == 0) Color.rgb(180, 0, 0) else Color.BLACK
            1 -> if (frameCount % 2 == 0) Color.BLACK else Color.rgb(220, 220, 220)
            2 -> when (frameCount % 4) { 0 -> Color.BLACK; 1 -> Color.rgb(0, 40, 60); 2 -> Color.rgb(90, 0, 90); else -> Color.rgb(20, 20, 20) }
            3 -> if (frameCount < 8) Color.BLACK else if (frameCount % 4 == 0) Color.rgb(110, 0, 0) else Color.BLACK
            else -> if (frameCount % 2 == 0) Color.rgb(40, 0, 50) else Color.rgb(130, 0, 0)
        }
        canvas.drawColor(bg)

        val sx = Random.nextFloat() * 54f - 27f
        val sy = Random.nextFloat() * 54f - 27f
        val scale = 1.0f + 0.14f * sin(frameCount * 0.9f)

        canvas.save()
        canvas.translate(w / 2f + sx, h / 2f + sy)
        canvas.scale(scale, scale)
        val r = minOf(w, h) * 0.42f

        when (screamerType) {
            0 -> {
                paint.color = Color.rgb(135, 0, 0); canvas.drawOval(-r, -r * 1.25f, r, r * 1.25f, paint)
                paint.color = Color.BLACK; canvas.drawCircle(-r * 0.42f, -r * 0.25f, r * 0.28f, paint); canvas.drawCircle(r * 0.42f, -r * 0.25f, r * 0.28f, paint)
                paint.color = if (frameCount % 2 == 0) Color.YELLOW else Color.WHITE
                canvas.drawCircle(-r * 0.42f + Random.nextFloat() * 14f - 7f, -r * 0.25f, r * 0.08f, paint)
                canvas.drawCircle(r * 0.42f + Random.nextFloat() * 14f - 7f, -r * 0.25f, r * 0.08f, paint)
                drawMouth(canvas, r, 0.55f, Color.BLACK, Color.WHITE)
            }
            1 -> {
                paint.color = Color.rgb(235, 235, 235); canvas.drawOval(-r * 0.85f, -r * 1.3f, r * 0.85f, r * 1.3f, paint)
                paint.color = Color.BLACK; canvas.drawOval(-r * 0.58f, -r * 0.45f, -r * 0.12f, r * 0.05f, paint); canvas.drawOval(r * 0.12f, -r * 0.45f, r * 0.58f, r * 0.05f, paint)
                paint.color = Color.RED; canvas.drawCircle(-r * 0.35f, -r * 0.2f, r * 0.04f, paint); canvas.drawCircle(r * 0.35f, -r * 0.2f, r * 0.04f, paint)
                drawMouth(canvas, r, 0.62f, Color.BLACK, Color.rgb(200, 200, 200))
            }
            2 -> {
                paint.color = Color.CYAN; canvas.drawCircle(-14f, -r * 0.1f, r, paint)
                paint.color = Color.MAGENTA; canvas.drawCircle(14f, -r * 0.1f, r, paint)
                paint.color = Color.WHITE; canvas.drawCircle(0f, -r * 0.1f, r, paint)
                paint.color = Color.BLACK; canvas.drawRect(-r * 0.65f, -r * 0.4f, -r * 0.15f, r * 0.05f, paint); canvas.drawRect(r * 0.15f, -r * 0.4f, r * 0.65f, r * 0.05f, paint)
                paint.color = Color.RED; canvas.drawCircle(-r * 0.4f, -r * 0.18f, r * 0.07f, paint); canvas.drawCircle(r * 0.4f, -r * 0.18f, r * 0.07f, paint)
                drawMouth(canvas, r, 0.45f, Color.BLACK, Color.RED)
            }
            3 -> {
                val zr = r * (frameCount / 12f).coerceIn(0.2f, 1.5f)
                paint.color = Color.WHITE; canvas.drawCircle(-zr * 0.55f, -zr * 0.15f, zr * 0.38f, paint); canvas.drawCircle(zr * 0.55f, -zr * 0.15f, zr * 0.38f, paint)
                paint.color = Color.RED; canvas.drawCircle(-zr * 0.55f, -zr * 0.15f, zr * 0.15f, paint); canvas.drawCircle(zr * 0.55f, -zr * 0.15f, zr * 0.15f, paint)
                paint.color = Color.BLACK; canvas.drawCircle(-zr * 0.55f, -zr * 0.15f, zr * 0.06f, paint); canvas.drawCircle(zr * 0.55f, -zr * 0.15f, zr * 0.06f, paint)
                drawMouth(canvas, zr, 0.6f, Color.BLACK, Color.WHITE)
            }
            else -> {
                paint.color = Color.WHITE; canvas.drawCircle(0f, 0f, r, paint)
                paint.color = Color.rgb(0, 180, 0); canvas.drawCircle(-r * 0.42f, -r * 0.25f, r * 0.26f, paint); canvas.drawCircle(r * 0.42f, -r * 0.25f, r * 0.26f, paint)
                paint.color = Color.BLACK; canvas.drawCircle(-r * 0.42f, -r * 0.25f, r * 0.11f, paint); canvas.drawCircle(r * 0.42f, -r * 0.25f, r * 0.11f, paint)
                paint.color = Color.RED; canvas.drawCircle(0f, r * 0.02f, r * 0.18f, paint)
                drawMouth(canvas, r, 0.6f, Color.rgb(160, 0, 0), Color.YELLOW)
            }
        }
        canvas.restore()

        for (i in 0..16) {
            paint.color = if (Random.nextBoolean()) Color.argb(130, 255, 0, 0) else Color.argb(110, 255, 255, 255)
            val ry = Random.nextFloat() * h
            canvas.drawRect(0f, ry, w, ry + Random.nextFloat() * 10f, paint)
        }
        postInvalidateOnAnimation()
    }

    private fun drawMouth(canvas: Canvas, r: Float, yRatio: Float, mouthColor: Int, teethColor: Int) {
        val top = r * (yRatio - 0.35f); val bottom = r * (yRatio + 0.45f)
        val left = -r * 0.68f; val right = r * 0.68f
        paint.color = mouthColor; canvas.drawOval(left, top, right, bottom, paint)
        paint.color = teethColor; teethPath.reset()
        val steps = 8; val stepW = (right - left) / steps
        for (i in 0 until steps) {
            val x1 = left + i * stepW; val xm = x1 + stepW / 2f; val x2 = x1 + stepW
            teethPath.moveTo(x1, top + 6f); teethPath.lineTo(xm, top + (bottom - top) * 0.45f); teethPath.lineTo(x2, top + 6f)
            teethPath.moveTo(x1, bottom - 6f); teethPath.lineTo(xm, bottom - (bottom - top) * 0.45f); teethPath.lineTo(x2, bottom - 6f)
        }
        canvas.drawPath(teethPath, paint)
    }
}

object ScreamerOverlayManager {
    private var currentView: ScreamerView? = null
    private var windowManager: WindowManager? = null
    private val synthesizer = SoundSynthesizer()
    private val handler = Handler(Looper.getMainLooper())
    private var hideRunnable: Runnable? = null
    private var savedVolume: Int? = null
    private var wakeLock: PowerManager.WakeLock? = null

    fun showScreamer(context: Context, screamerId: Int, volumePercent: Int, durationSeconds: Int) {
        handler.post {
            val appCtx = context.applicationContext
            if (!Settings.canDrawOverlays(appCtx)) return@post
            hideRunnable?.let { handler.removeCallbacks(it) }
            removeViewOnly()

            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (savedVolume == null) savedVolume = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val targetVol = ((maxVol * volumePercent) / 100f).roundToInt().coerceIn(0, maxVol)
            try { am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0) } catch (_: SecurityException) {}

            try {
                val pm = appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager
                if (wakeLock?.isHeld == true) wakeLock?.release()
                @Suppress("DEPRECATION")
                wakeLock = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP, "Screamer:Wake")
                    .apply { acquire(durationSeconds * 1000L + 1000L) }
            } catch (_: Exception) {}

            vibrate(appCtx, true)
            synthesizer.start(screamerId)

            val wm = appCtx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            windowManager = wm
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

            @Suppress("DEPRECATION")
            val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_FULLSCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED

            val params = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, type, flags, PixelFormat.TRANSLUCENT).apply {
                gravity = Gravity.CENTER
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }

            val view = ScreamerView(appCtx, screamerId)
            try { wm.addView(view, params); currentView = view } catch (_: Exception) { stopAndRestore(appCtx); return@post }

            val r = Runnable { stopAndRestore(appCtx) }
            hideRunnable = r
            handler.postDelayed(r, durationSeconds * 1000L)
        }
    }

    private fun vibrate(ctx: Context, start: Boolean) {
        try {
            val vib = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            else @Suppress("DEPRECATION") (ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator)
            if (!start) { vib.cancel(); return }
            val pat = longArrayOf(0, 180, 60, 220, 60, 180)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) vib.vibrate(VibrationEffect.createWaveform(pat, 0))
            else @Suppress("DEPRECATION") vib.vibrate(pat, 0)
        } catch (_: Exception) {}
    }

    private fun removeViewOnly() {
        currentView?.let { try { windowManager?.removeViewImmediate(it) } catch (_: Exception) {} }
        currentView = null
    }

    fun stopAndRestore(context: Context) {
        val appCtx = context.applicationContext
        synthesizer.stop()
        vibrate(appCtx, false)
        removeViewOnly()
        savedVolume?.let { vol ->
            try { (appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0) } catch (_: Exception) {}
        }
        savedVolume = null
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }
}

class RabbitForegroundService : Service() {
    companion object {
        const val CHANNEL_ID = "rabbit_bg_channel"
        @Volatile var isRunning = false
            private set
        @Volatile var isOnline = false
            private set
        var statusListener: (() -> Unit)? = null
    }
    private var fb: FirebaseManager? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Фоновый режим Кролика", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Screamer Prank активен")
            .setContentText("Режим Кролика работает в фоне")
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()

        ServiceCompat.startForeground(this, 777, notif, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        isRunning = true; statusListener?.invoke()

        fb?.shutdown()
        val manager = FirebaseManager(this, Config.getFirebaseUrl(this))
        fb = manager
        val room = Config.getRoomCode(this)
        val uid = Config.getUserId(this)
        manager.connectUser(room, uid, Config.getUserName(this).ifBlank { "Кролик" }, Config.ROLE_RABBIT) { ok ->
            isOnline = ok; statusListener?.invoke()
        }
        manager.observeCommands(room, uid) { id, _ ->
            ScreamerOverlayManager.showScreamer(this, id, Config.getVolumePercent(this), Config.getDurationSeconds(this))
        }
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        fb?.shutdown(); fb = null
        isRunning = false; isOnline = false; statusListener?.invoke()
    }
}

class MainActivity : AppCompatActivity() {
    private lateinit var etRoomCode: EditText
    private lateinit var etUserName: EditText
    private lateinit var etFirebaseUrl: EditText
    private lateinit var layoutServer: LinearLayout
    private lateinit var btnHunter: Button
    private lateinit var btnRabbit: Button
    private lateinit var panelHunter: LinearLayout
    private lateinit var panelRabbit: LinearLayout
    private lateinit var btnHunterConnect: Button
    private lateinit var tvHunterStatus: TextView
    private lateinit var llRabbitsList: LinearLayout
    private lateinit var btnSendScreamer: Button
    private lateinit var btnPermOverlay: Button
    private lateinit var btnPermNotif: Button
    private lateinit var btnPermBattery: Button
    private lateinit var tvVol: TextView
    private lateinit var sbVol: SeekBar
    private lateinit var tvDur: TextView
    private lateinit var sbDur: SeekBar
    private lateinit var btnToggleRabbit: Button
    private lateinit var tvRabbitStatus: TextView

    private var hunterFb: FirebaseManager? = null
    private var isHunterConnected = false
    private var selectedRabbitId: String? = null
    private var rabbitsCache: List<RoomUser> = emptyList()
    private var selectedScreamer = -1

    private val notifLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { refreshPerms() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        loadValues()
        applyRole(Config.getRole(this))
    }

    override fun onResume() {
        super.onResume()
        refreshPerms()
        refreshRabbitUi()
        RabbitForegroundService.statusListener = { runOnUiThread { refreshRabbitUi() } }
    }

    override fun onPause() {
        super.onPause()
        saveInputs()
        RabbitForegroundService.statusListener = null
    }

    override fun onDestroy() {
        super.onDestroy()
        hunterFb?.shutdown()
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.parseColor("#120606")); isFillViewport = true }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(36, 36, 36, 36) }
        scroll.addView(root)

        fun label(text: String, size: Float = 14f, color: String = "#FFFFFF", bold: Boolean = false) = TextView(this).apply {
            this.text = text; textSize = size; setTextColor(Color.parseColor(color))
            if (bold) setTypeface(null, Typeface.BOLD)
            setPadding(0, 8, 0, 8)
        }

        fun card() = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#1E0E0E")); setPadding(28, 28, 28, 28)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 24 }
        }

        root.addView(label("💀 SCREAMER PRANK", 24f, "#FF2A2A", true).apply { gravity = Gravity.CENTER })
        root.addView(label("Комнаты • Охотники и Кролики", 13f, "#B09090").apply { gravity = Gravity.CENTER })

        val cTop = card()
        etRoomCode = EditText(this).apply { hint = "Код комнаты (например: 666)"; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) }
        etUserName = EditText(this).apply { hint = "Твой ник"; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY) }
        val btnToggleSrv = Button(this).apply { text = "⚙ Адрес базы (Firebase)"; setBackgroundColor(Color.parseColor("#2A1818")); setTextColor(Color.LTGRAY) }
        layoutServer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        etFirebaseUrl = EditText(this).apply { hint = "https://твой-проект-default-rtdb.firebaseio.com"; setTextColor(Color.WHITE); setHintTextColor(Color.GRAY); inputType = InputType.TYPE_TEXT_VARIATION_URI }
        layoutServer.addView(etFirebaseUrl)
        btnToggleSrv.setOnClickListener { layoutServer.visibility = if (layoutServer.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        cTop.addView(etRoomCode); cTop.addView(etUserName); cTop.addView(btnToggleSrv); cTop.addView(layoutServer)
        root.addView(cTop)

        val roleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 24 }
        }
        btnHunter = Button(this).apply { text = "🔪 Охотник"; setTextColor(Color.WHITE); layoutParams = LinearLayout.LayoutParams(0, 140, 1f).apply { marginEnd = 10 } }
        btnRabbit = Button(this).apply { text = "🐰 Кролик"; setTextColor(Color.WHITE); layoutParams = LinearLayout.LayoutParams(0, 140, 1f).apply { marginStart = 10 } }
        btnHunter.setOnClickListener { Config.setRole(this, Config.ROLE_HUNTER); applyRole(Config.ROLE_HUNTER) }
        btnRabbit.setOnClickListener { Config.setRole(this, Config.ROLE_RABBIT); applyRole(Config.ROLE_RABBIT) }
        roleRow.addView(btnHunter); roleRow.addView(btnRabbit)
        root.addView(roleRow)

        panelHunter = card()
        btnHunterConnect = Button(this).apply { text = "Войти в комнату как Охотник"; setBackgroundColor(Color.parseColor("#4A1515")); setTextColor(Color.WHITE) }
        btnHunterConnect.setOnClickListener { if (isHunterConnected) disconnectHunter() else connectHunter() }
        tvHunterStatus = label("Статус: не подключено", 13f, "#CCCCCC")
        llRabbitsList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#140808")); setPadding(16, 16, 16, 16) }

        val rg = RadioGroup(this)
        val screamers = listOf(-1 to "🎲 Случайный скример", 0 to "👹 Красный демон + адский визг", 1 to "👻 Белый призрак + резкий крик", 2 to "👾 Глитч-череп + цифровой срыв", 3 to "👁 Глаза из тьмы + удар баса", 4 to "🤡 Психопат + безумный писк")
        screamers.forEachIndexed { idx, (id, title) ->
            val rb = RadioButton(this).apply {
                this.id = View.generateViewId(); text = title; setTextColor(Color.WHITE)
                setOnClickListener { selectedScreamer = id }
                if (idx == 0) isChecked = true
            }
            rg.addView(rb)
        }

        btnSendScreamer = Button(this).apply {
            text = "💀 КИНУТЬ СКРИМЕР!"; textSize = 17f; setTypeface(null, Typeface.BOLD)
            setBackgroundColor(Color.parseColor("#D50000")); setTextColor(Color.WHITE)
            setOnClickListener { sendScreamerClick() }
        }

        panelHunter.addView(btnHunterConnect); panelHunter.addView(tvHunterStatus)
        panelHunter.addView(label("1. Выбери Кролика:", 14f, "#FF6B6B", true))
        panelHunter.addView(llRabbitsList)
        panelHunter.addView(label("2. Выбери скример:", 14f, "#FF6B6B", true))
        panelHunter.addView(rg); panelHunter.addView(btnSendScreamer)
        root.addView(panelHunter)

        panelRabbit = card()
        btnPermOverlay = Button(this).apply { setBackgroundColor(Color.parseColor("#332222")); setTextColor(Color.WHITE) }
        btnPermNotif = Button(this).apply { setBackgroundColor(Color.parseColor("#332222")); setTextColor(Color.WHITE) }
        btnPermBattery = Button(this).apply { setBackgroundColor(Color.parseColor("#332222")); setTextColor(Color.WHITE) }
        btnPermOverlay.setOnClickListener { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) }
        btnPermNotif.setOnClickListener { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        btnPermBattery.setOnClickListener {
            try { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
            catch (_: Exception) { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }

        tvVol = label("Громкость: 75%")
        sbVol = SeekBar(this).apply {
            max = 100
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) { tvVol.text = "Громкость: $p%"; Config.setVolumePercent(this@MainActivity, p) }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        tvDur = label("Длительность: 3 сек")
        sbDur = SeekBar(this).apply {
            max = 9
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, f: Boolean) { val sec = p + 1; tvDur.text = "Длительность: $sec сек"; Config.setDurationSeconds(this@MainActivity, sec) }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }

        val btnTest = Button(this).apply {
            text = "🧪 Проверить на себе"; setBackgroundColor(Color.parseColor("#424242")); setTextColor(Color.WHITE)
            setOnClickListener {
                if (!Settings.canDrawOverlays(this@MainActivity)) toast("Сначала разреши 'Поверх других окон'!")
                else ScreamerOverlayManager.showScreamer(this@MainActivity, Random.nextInt(5), Config.getVolumePercent(this@MainActivity), Config.getDurationSeconds(this@MainActivity))
            }
        }
        btnToggleRabbit = Button(this).apply {
            textSize = 15f; setTypeface(null, Typeface.BOLD); setTextColor(Color.WHITE)
            setOnClickListener { toggleRabbitService() }
        }
        tvRabbitStatus = label("Статус: выключен", 13f, "#CCCCCC").apply { gravity = Gravity.CENTER }

        panelRabbit.addView(label("1. Разрешения для фона:", 14f, "#FF6B6B", true))
        panelRabbit.addView(btnPermOverlay); panelRabbit.addView(btnPermNotif); panelRabbit.addView(btnPermBattery)
        panelRabbit.addView(label("2. Настройки скримера:", 14f, "#FF6B6B", true))
        panelRabbit.addView(tvVol); panelRabbit.addView(sbVol); panelRabbit.addView(tvDur); panelRabbit.addView(sbDur)
        panelRabbit.addView(btnTest); panelRabbit.addView(btnToggleRabbit); panelRabbit.addView(tvRabbitStatus)
        root.addView(panelRabbit)

        setContentView(scroll)
    }

    private fun loadValues() {
        etRoomCode.setText(Config.getRoomCode(this))
        etUserName.setText(Config.getUserName(this))
        val url = Config.getFirebaseUrl(this)
        etFirebaseUrl.setText(url)
        layoutServer.visibility = if (url.contains("ТВОЙ-ПРОЕКТ") || !url.startsWith("https://")) View.VISIBLE else View.GONE
        sbVol.progress = Config.getVolumePercent(this)
        sbDur.progress = Config.getDurationSeconds(this) - 1
    }

    private fun saveInputs() {
        Config.setRoomCode(this, etRoomCode.text.toString().ifBlank { "666" })
        Config.setUserName(this, etUserName.text.toString().trim())
        val u = etFirebaseUrl.text.toString().trim()
        if (u.isNotBlank()) Config.setFirebaseUrl(this, u)
    }

    private fun applyRole(role: String) {
        if (role == Config.ROLE_HUNTER) {
            panelHunter.visibility = View.VISIBLE; panelRabbit.visibility = View.GONE
            btnHunter.setBackgroundColor(Color.parseColor("#B71C1C")); btnRabbit.setBackgroundColor(Color.parseColor("#332222"))
        } else {
            panelHunter.visibility = View.GONE; panelRabbit.visibility = View.VISIBLE
            btnHunter.setBackgroundColor(Color.parseColor("#332222")); btnRabbit.setBackgroundColor(Color.parseColor("#2E7D32"))
        }
    }

    private fun validateUrl(): Boolean {
        val url = Config.getFirebaseUrl(this)
        if (!url.startsWith("https://") || url.contains("ТВОЙ-ПРОЕКТ")) {
            layoutServer.visibility = View.VISIBLE
            toast("Вставь свою ссылку из Firebase Realtime Database!")
            return false
        }
        return true
    }

    private fun connectHunter() {
        saveInputs()
        if (!validateUrl()) return
        val room = Config.getRoomCode(this)
        val fb = FirebaseManager(this, Config.getFirebaseUrl(this))
        hunterFb?.shutdown(); hunterFb = fb; isHunterConnected = true
        btnHunterConnect.text = "Выйти из комнаты"
        tvHunterStatus.text = "Подключение к комнате '$room'..."
        fb.connectUser(room, Config.getUserId(this), Config.getUserName(this).ifBlank { "Охотник" }, Config.ROLE_HUNTER) { ok ->
            runOnUiThread { tvHunterStatus.text = if (ok) "🟢 В сети | Комната: $room" else "🟡 Ожидание связи..." }
        }
        fb.observeRabbits(room) { list -> runOnUiThread { rabbitsCache = list; renderRabbits() } }
    }

    private fun disconnectHunter() {
        hunterFb?.shutdown(); hunterFb = null; isHunterConnected = false; selectedRabbitId = null; rabbitsCache = emptyList()
        btnHunterConnect.text = "Войти в комнату как Охотник"; tvHunterStatus.text = "Статус: отключено"; renderRabbits()
    }

    private fun renderRabbits() {
        llRabbitsList.removeAllViews()
        if (rabbitsCache.isEmpty()) {
            llRabbitsList.addView(TextView(this).apply {
                text = if (isHunterConnected) "Кроликов в комнате пока нет..." else "Войди в комнату"
                setTextColor(Color.GRAY); setPadding(16, 16, 16, 16)
            })
            return
        }
        if (selectedRabbitId == null || rabbitsCache.none { it.userId == selectedRabbitId }) selectedRabbitId = rabbitsCache.first().userId
        for (r in rabbitsCache) {
            val sel = r.userId == selectedRabbitId
            llRabbitsList.addView(TextView(this).apply {
                text = "${if (sel) "🎯 " else "   "}${r.name} — ${if (r.online) "🟢 В сети" else "⚫ Не в сети"}"
                textSize = 15f; setTextColor(if (r.online) Color.WHITE else Color.GRAY)
                setBackgroundColor(Color.parseColor(if (sel) "#4D1515" else "#1D1010"))
                setPadding(24, 24, 24, 24)
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = 8 }
                setOnClickListener { selectedRabbitId = r.userId; renderRabbits() }
            })
        }
    }

    private fun sendScreamerClick() {
        if (!isHunterConnected) return toast("Сначала войди в комнату!")
        val target = selectedRabbitId ?: return toast("Выбери Кролика!")
        val sid = if (selectedScreamer == -1) Random.nextInt(5) else selectedScreamer
        btnSendScreamer.isEnabled = false
        hunterFb?.sendScreamer(Config.getRoomCode(this), target, sid, Config.getUserName(this).ifBlank { "Охотник" }) { _, msg ->
            runOnUiThread { btnSendScreamer.isEnabled = true; toast(msg) }
        }
    }

    private fun toggleRabbitService() {
        saveInputs()
        if (RabbitForegroundService.isRunning) {
            stopService(Intent(this, RabbitForegroundService::class.java))
        } else {
            if (!validateUrl()) return
            if (!Settings.canDrawOverlays(this)) {
                toast("Разреши 'Поверх других окон'!"); btnPermOverlay.performClick(); return
            }
            ContextCompat.startForegroundService(this, Intent(this, RabbitForegroundService::class.java))
        }
    }

    private fun refreshPerms() {
        btnPermOverlay.text = if (Settings.canDrawOverlays(this)) "✅ Поверх других окон: ОК" else "⚠️ Разрешить: Поверх других окон"
        val hasNotif = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED else true
        btnPermNotif.text = if (hasNotif) "✅ Уведомления: ОК" else "⚠️ Разрешить уведомления"
        val bat = (getSystemService(POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(packageName)
        btnPermBattery.text = if (bat) "✅ Батарея: Без ограничений" else "⚠️ Не экономить батарею"
    }

    private fun refreshRabbitUi() {
        if (RabbitForegroundService.isRunning) {
            btnToggleRabbit.text = "⏹ ВЫКЛЮЧИТЬ ФОНОВЫЙ РЕЖИМ"; btnToggleRabbit.setBackgroundColor(Color.parseColor("#B71C1C"))
            tvRabbitStatus.text = if (RabbitForegroundService.isOnline) "Работает в фоне | 🟢 В сети" else "Работает в фоне | 🟡 Подключение..."
        } else {
            btnToggleRabbit.text = "▶ ВКЛЮЧИТЬ ФОНОВЫЙ РЕЖИМ"; btnToggleRabbit.setBackgroundColor(Color.parseColor("#2E7D32"))
            tvRabbitStatus.text = "Статус: выключен"
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}