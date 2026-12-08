package com.noor.quran

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.view.Surface
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var sensorManager: SensorManager
    private var rotationSensor: Sensor? = null
    private var accelerometer: Sensor? = null
    private var magneticSensor: Sensor? = null
    private var compassRequested = false
    private var sensorsRegistered = false
    @Volatile private var declination = 0f

    private var pendingWebPermission: PermissionRequest? = null
    private var pendingGeoOrigin: String? = null
    private var pendingGeoCallback: GeolocationPermissions.Callback? = null

    private val gravityValues = FloatArray(3)
    private val magneticValues = FloatArray(3)
    private var hasGravity = false
    private var hasMagnetic = false

    private val compassListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val rotationMatrix = FloatArray(9)
            val adjustedMatrix = FloatArray(9)
            val orientation = FloatArray(3)

            val matrixReady = when (event.sensor.type) {
                Sensor.TYPE_ROTATION_VECTOR -> {
                    SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                    true
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    event.values.copyInto(gravityValues)
                    hasGravity = true
                    hasGravity && hasMagnetic && SensorManager.getRotationMatrix(
                        rotationMatrix, null, gravityValues, magneticValues
                    )
                }
                Sensor.TYPE_MAGNETIC_FIELD -> {
                    event.values.copyInto(magneticValues)
                    hasMagnetic = true
                    hasGravity && hasMagnetic && SensorManager.getRotationMatrix(
                        rotationMatrix, null, gravityValues, magneticValues
                    )
                }
                else -> false
            }
            if (!matrixReady) return

            val (axisX, axisY) = when (windowManager.defaultDisplay.rotation) {
                Surface.ROTATION_90 -> SensorManager.AXIS_Y to SensorManager.AXIS_MINUS_X
                Surface.ROTATION_180 -> SensorManager.AXIS_MINUS_X to SensorManager.AXIS_MINUS_Y
                Surface.ROTATION_270 -> SensorManager.AXIS_MINUS_Y to SensorManager.AXIS_X
                else -> SensorManager.AXIS_X to SensorManager.AXIS_Y
            }
            if (!SensorManager.remapCoordinateSystem(rotationMatrix, axisX, axisY, adjustedMatrix)) return
            SensorManager.getOrientation(adjustedMatrix, orientation)

            val magneticHeading = Math.toDegrees(orientation[0].toDouble()).toFloat()
            val trueHeading = ((magneticHeading + declination + 360f) % 360f)
            runOnUiThread {
                if (::webView.isInitialized) {
                    webView.evaluateJavascript(
                        "window.onNativeCompassHeading && window.onNativeCompassHeading($trueHeading)", null
                    )
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
            val message = if (accuracy == SensorManager.SENSOR_STATUS_UNRELIABLE)
                "دقة البوصلة منخفضة؛ عاير الهاتف بتحريكه برفق على شكل رقم 8."
            else "حساس البوصلة يعمل."
            runOnUiThread {
                if (::webView.isInitialized) {
                    val safe = message.replace("'", "\\'")
                    webView.evaluateJavascript(
                        "window.onNativeCompassStatus && window.onNativeCompassStatus('$safe')", null
                    )
                }
            }
        }
    }

    private inner class CompassBridge {
        @JavascriptInterface
        fun start() {
            runOnUiThread {
                compassRequested = true
                registerCompassSensors()
            }
        }

        @JavascriptInterface
        fun stop() {
            runOnUiThread {
                compassRequested = false
                unregisterCompassSensors()
            }
        }

        @JavascriptInterface
        fun setLocation(latitude: Double, longitude: Double) {
            if (latitude in -90.0..90.0 && longitude in -180.0..180.0) {
                declination = GeomagneticField(
                    latitude.toFloat(), longitude.toFloat(), 0f, System.currentTimeMillis()
                ).declination
            }
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        pendingWebPermission?.let { request ->
            val granted = results[Manifest.permission.RECORD_AUDIO] == true ||
                hasPermission(Manifest.permission.RECORD_AUDIO)
            if (granted) request.grant(request.resources) else request.deny()
            pendingWebPermission = null
        }
        pendingGeoCallback?.let { callback ->
            val granted = results[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                results[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
                hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
                hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
            callback.invoke(pendingGeoOrigin, granted, false)
            pendingGeoCallback = null
            pendingGeoOrigin = null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        rotationSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        magneticSensor = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

        webView = WebView(this)
        webView.addJavascriptInterface(CompassBridge(), "AndroidCompass")
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            setGeolocationEnabled(true)
        }

        webView.webViewClient = WebViewClient()
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                val needsMic = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                if (!needsMic) {
                    request.deny()
                    return
                }
                if (hasPermission(Manifest.permission.RECORD_AUDIO)) {
                    request.grant(request.resources)
                } else {
                    pendingWebPermission = request
                    permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                }
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String,
                callback: GeolocationPermissions.Callback
            ) {
                if (hasPermission(Manifest.permission.ACCESS_FINE_LOCATION) ||
                    hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)) {
                    callback.invoke(origin, true, false)
                } else {
                    pendingGeoOrigin = origin
                    pendingGeoCallback = callback
                    permissionLauncher.launch(arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    ))
                }
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else finish()
            }
        })

        // Keep loading the Quran app interface, not this Kotlin source file.
        webView.loadUrl("file:///android_asset/index.html")
    }

    private fun registerCompassSensors() {
        if (sensorsRegistered) return
        val primary = rotationSensor
        if (primary != null) {
            sensorsRegistered = sensorManager.registerListener(
                compassListener, primary, SensorManager.SENSOR_DELAY_UI
            )
        } else {
            hasGravity = false
            hasMagnetic = false
            val gravityOk = accelerometer?.let {
                sensorManager.registerListener(compassListener, it, SensorManager.SENSOR_DELAY_UI)
            } ?: false
            val magneticOk = magneticSensor?.let {
                sensorManager.registerListener(compassListener, it, SensorManager.SENSOR_DELAY_UI)
            } ?: false
            sensorsRegistered = gravityOk || magneticOk
        }
        if (!sensorsRegistered && ::webView.isInitialized) {
            webView.evaluateJavascript(
                "window.onNativeCompassStatus && window.onNativeCompassStatus('لا توجد حساسات بوصلة متاحة في هذا الهاتف.')", null
            )
        }
    }

    private fun unregisterCompassSensors() {
        if (sensorsRegistered) sensorManager.unregisterListener(compassListener)
        sensorsRegistered = false
    }

    override fun onResume() {
        super.onResume()
        if (compassRequested) registerCompassSensors()
    }

    override fun onPause() {
        unregisterCompassSensors()
        super.onPause()
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
}
