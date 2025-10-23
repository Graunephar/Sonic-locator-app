package graunephar.lol.soniclocator

import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Button
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import com.google.android.gms.location.*
import graunephar.lol.soniclocator.ui.theme.SonicLocatorTheme
import kotlin.math.max
import kotlin.math.min

class MainActivity : ComponentActivity() {

    // --- Location ---
    private lateinit var fusedClient: FusedLocationProviderClient
    private var locationCallback: LocationCallback? = null

    // --- Sound ---
    private lateinit var soundPool: SoundPool
    private var beepId: Int = 0
    private var farId: Int = 0
    private var beepLoaded = false
    private var farLoaded = false
    private var nearLoopStreamId: Int = 0 // >0 when continuous loop is playing

    // --- Schedulers ---
    private val midHandler = Handler(Looper.getMainLooper())
    private var midSchedulerRunning = false

    private val farHandler = Handler(Looper.getMainLooper())
    private var farSchedulerRunning = false

    // --- Track latest distance ---
    private var currentDistance: Float? = null

    // --- Target ---
    private val targetLat = 56.115383
    private val targetLon = 9.659731

    // --- Thresholds (edit here if needed) ---
    private val nearThresholdMeters = 50f       // <= 50 m → continuous
    private val maxDistanceMeters = 2000f       // > 2000 m → far ping every 30 s

    // --- Mid-zone cadence (50..2000 m): closer = faster ---
    private val midMinIntervalMs = 1500L        // just outside 50 m
    private val midMaxIntervalMs = 6000L        // near 2000 m
    // Mid-zone volume mapping (closer = louder)
    private val midMinVolume = 0.35f            // at ~2000 m
    private val midMaxVolume = 1.0f             // near 50 m

    // --- Far ping interval (>2000 m) ---
    private val farBeepIntervalMs = 30_000L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Keep screen on while visible
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // Location client
        fusedClient = LocationServices.getFusedLocationProviderClient(this)

        // SoundPool
        val audioAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        soundPool = SoundPool.Builder()
            .setMaxStreams(2)
            .setAudioAttributes(audioAttrs)
            .build()

        // Load sounds (add res/raw/beep.mp3 and res/raw/far.mp3)
        beepId = soundPool.load(this, R.raw.beep, 1)
        farId  = soundPool.load(this, R.raw.far, 1)
        soundPool.setOnLoadCompleteListener { _, sampleId, status ->
            if (status == 0) {
                if (sampleId == beepId) beepLoaded = true
                if (sampleId == farId)  farLoaded  = true
                currentDistance?.let { updatePlaybackForDistance(it) }
            }
        }

        setContent {
            SonicLocatorTheme {
                var distance by remember { mutableStateOf<Float?>(null) }
                var tracking by remember { mutableStateOf(true) } // auto-start

                LaunchedEffect(tracking) {
                    if (tracking) {
                        startTracking { d ->
                            distance = d
                            currentDistance = d
                            updatePlaybackForDistance(d)
                        }
                    } else {
                        stopTracking()
                        stopNearLoop()
                        stopMidScheduler()
                        stopFarScheduler()
                    }
                }

                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .padding(innerPadding)
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Target: $targetLat, $targetLon")
                        Text(distance?.let { "${it.toInt()} m" } ?: "waiting for GPS…")

                        if (tracking) {
                            Button(onClick = { tracking = false }) { Text("Stop") }
                        } else {
                            Button(onClick = { tracking = true }) { Text("Start") }
                        }
                    }
                }
            }
        }
    }

    // --- Location ---

    private fun startTracking(onDistanceUpdate: (Float) -> Unit) {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
            return
        }

        // Kickstart with last known
        fusedClient.lastLocation.addOnSuccessListener { loc ->
            loc?.let {
                val d = calcDistance(it.latitude, it.longitude)
                onDistanceUpdate(d)
            }
        }

        @Suppress("DEPRECATION")
        val request = LocationRequest.create().apply {
            interval = 2000L
            fastestInterval = 1000L
            priority = LocationRequest.PRIORITY_HIGH_ACCURACY
        }

        locationCallback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                val loc = result.lastLocation
                Log.d("GPS", "Got location: $loc")
                loc?.let {
                    val d = calcDistance(it.latitude, it.longitude)
                    onDistanceUpdate(d)
                }
            }
        }
        fusedClient.requestLocationUpdates(request, locationCallback!!, Looper.getMainLooper())
    }

    private fun stopTracking() {
        locationCallback?.let { fusedClient.removeLocationUpdates(it) }
        locationCallback = null
    }

    private fun calcDistance(lat: Double, lon: Double): Float {
        val out = FloatArray(1)
        Location.distanceBetween(lat, lon, targetLat, targetLon, out)
        return out[0]
    }

    // --- Playback state machine ---

    private fun updatePlaybackForDistance(distance: Float) {
        when {
            // NEAR (≤ 50 m): continuous loop
            distance <= nearThresholdMeters -> {
                startNearLoop()
                stopMidScheduler()
                stopFarScheduler()
            }
            // MID (50..2000 m): periodic beep with distance-mapped interval + volume
            distance <= maxDistanceMeters -> {
                stopNearLoop()
                startMidScheduler()
                stopFarScheduler()
            }
            // FAR (> 2000 m): far ping every 30s
            else -> {
                stopNearLoop()
                stopMidScheduler()
                startFarScheduler()
            }
        }
    }

    // --- NEAR continuous loop ---

    private fun startNearLoop() {
        if (!beepLoaded) return
        if (nearLoopStreamId > 0) {
            soundPool.setVolume(nearLoopStreamId, 1f, 1f)
            return
        }
        nearLoopStreamId = soundPool.play(
            beepId,
            1f, 1f,
            1,
            -1,    // loop forever
            1f
        )
    }

    private fun stopNearLoop() {
        if (nearLoopStreamId > 0) {
            soundPool.stop(nearLoopStreamId)
            nearLoopStreamId = 0
        }
    }

    // --- MID periodic beep (distance-relative interval + volume) ---

    private fun startMidScheduler() {
        if (midSchedulerRunning) return
        midSchedulerRunning = true
        scheduleNextMidBeep(0L) // immediate first beep
    }

    private fun stopMidScheduler() {
        midSchedulerRunning = false
        midHandler.removeCallbacksAndMessages(null)
    }

    private fun scheduleNextMidBeep(delayMs: Long) {
        midHandler.postDelayed({
            if (!midSchedulerRunning) return@postDelayed
            val d = currentDistance ?: (maxDistanceMeters + 1f)
            if (d in (nearThresholdMeters + 0.0001f)..maxDistanceMeters) {
                playMidBeepOnce(d)
            }
            val next = computeMidIntervalMs(d)
            scheduleNextMidBeep(next)
        }, delayMs)
    }

    private fun playMidBeepOnce(distance: Float) {
        if (!beepLoaded) return
        val vol = computeMidVolume(distance)
        soundPool.play(
            beepId,
            vol, vol,
            1,
            0,       // play once
            1f
        )
    }

    private fun computeMidIntervalMs(distance: Float): Long {
        // Map 50..2000 m → 1500..6000 ms (closer = faster)
        val n = ((distance - nearThresholdMeters) /
                (maxDistanceMeters - nearThresholdMeters)).coerceIn(0f, 1f)
        val ms = midMinIntervalMs + (midMaxIntervalMs - midMinIntervalMs) * n
        return ms.toLong()
    }

    private fun computeMidVolume(distance: Float): Float {
        // Map 50..2000 m → 1.0..0.35 (closer = louder)
        val n = ((distance - nearThresholdMeters) /
                (maxDistanceMeters - nearThresholdMeters)).coerceIn(0f, 1f)
        val vol = midMaxVolume - (midMaxVolume - midMinVolume) * n
        return vol.coerceIn(0f, 1f)
    }

    // --- FAR reminder (>2000 m) ---

    private fun startFarScheduler() {
        if (farSchedulerRunning) return
        farSchedulerRunning = true
        scheduleNextFarBeep(0L) // immediate first ping
    }

    private fun stopFarScheduler() {
        farSchedulerRunning = false
        farHandler.removeCallbacksAndMessages(null)
    }

    private fun scheduleNextFarBeep(delayMs: Long) {
        farHandler.postDelayed({
            if (!farSchedulerRunning) return@postDelayed
            val d = currentDistance
            if (d != null && d > maxDistanceMeters) {
                playFarBeepOnce()
            }
            scheduleNextFarBeep(farBeepIntervalMs)
        }, delayMs)
    }

    private fun playFarBeepOnce() {
        if (!farLoaded) return
        soundPool.play(
            farId,
            1f, 1f,
            1,
            0,     // once
            1f
        )
    }

    // --- Permission callback ---

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startTracking { d ->
                    currentDistance = d
                    updatePlaybackForDistance(d)
                }
            }
        }

    override fun onDestroy() {
        super.onDestroy()
        stopTracking()
        stopNearLoop()
        stopMidScheduler()
        stopFarScheduler()
        soundPool.release()
        // KEEP_SCREEN_ON flag clears when Activity finishes
    }
}