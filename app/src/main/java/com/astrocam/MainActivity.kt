package com.astrocam

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.*
import android.hardware.camera2.*
import android.media.ImageReader
import android.os.*
import android.provider.MediaStore
import android.view.*
import android.widget.*
import java.io.File
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val manager by lazy { getSystemService(CameraManager::class.java) }
    private val camId by lazy {
        manager.cameraIdList.first {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }
    }
    private val info by lazy { manager.getCameraCharacteristics(camId) }
    private val bg by lazy { Handler(HandlerThread("cam").apply { start() }.looper) }
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private lateinit var reader: ImageReader
    private lateinit var preview: SurfaceView
    private lateinit var status: TextView
    private lateinit var shutter: Button

    private var astro = false
    private var focus = 0f
    private var tilt = 0
    private var shotTilt = 0
    private var iso = 1600
    private var seconds = 1.0
    private var frames = 15
    private var busy = false
    private var capturing = false
    private var pending = 0
    private val files = mutableListOf<File>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val max = (info.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.upper ?: 100_000_000L) / 1e9
        val times = listOf(1.0, 2.0, 4.0, 8.0, 15.0, 30.0).filter { it < max } + max
        seconds = times.lastOrNull { it <= 8 } ?: times.first()

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }
        val width = resources.displayMetrics.widthPixels
        preview = SurfaceView(this)
        root.addView(preview, LinearLayout.LayoutParams(width, width * 4 / 3))
        status = TextView(this).apply { text = "Exposición máxima de tu cámara: %.2f s".format(max) }
        root.addView(status)
        val row = LinearLayout(this)
        row.visibility = View.GONE
        fun option(parent: LinearLayout, label: () -> String, change: () -> Unit) {
            val button = Button(this)
            button.isAllCaps = false
            button.text = label()
            button.setOnClickListener { if (!busy) { change(); button.text = label(); startPreview() } }
            val inRow = parent === row
            parent.addView(button, LinearLayout.LayoutParams(if (inRow) 0 else -1, -2, if (inRow) 1f else 0f))
        }
        option(root, { if (astro) "Modo: Estrellas" else "Modo: Foto" }) {
            astro = !astro
            row.visibility = if (astro) View.VISIBLE else View.GONE
        }
        option(row, { "ISO $iso" }) { iso = next(listOf(400, 800, 1600, 3200), iso) }
        option(row, { "%.1f s".format(seconds) }) { seconds = next(times, seconds) }
        option(row, { "x$frames" }) { frames = next(listOf(15, 30, 60), frames) }
        option(row, { if (focus == 0f) "Foco ∞" else "Foco $focus" }) { focus = next(listOf(0f, 0.05f, 0.1f, 0.2f, 0.3f), focus) }
        root.addView(row)
        shutter = Button(this).apply { text = "Tomar foto"; isAllCaps = false; setOnClickListener { shoot() } }
        root.addView(shutter)
        setContentView(root)
        object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o != OrientationEventListener.ORIENTATION_UNKNOWN) tilt = (o + 45) / 90 * 90 % 360
            }
        }.enable()

        preview.holder.setFixedSize(1440, 1080)
        preview.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) = open()
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, w: Int, h: Int) {}
            override fun surfaceDestroyed(holder: SurfaceHolder) {
                if (capturing) { capturing = false; done() }
                device?.close(); device = null; session = null
            }
        })
    }

    private fun <T> next(list: List<T>, current: T) = list[(list.indexOf(current) + 1) % list.size]
    private fun say(text: String) = runOnUiThread { status.text = text }
    private fun done() { busy = false; runOnUiThread { shutter.isEnabled = true } }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) open()
    }

    private fun open() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        val size = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            .getOutputSizes(ImageFormat.JPEG)
            .filter { it.width.toLong() * it.height <= 17_000_000 }
            .maxBy { it.width.toLong() * it.height }
        reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 4)
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireNextImage()
            val buffer = image.planes[0].buffer
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            image.close()
            val file = File(cacheDir, "f${files.size}.jpg")
            file.writeBytes(bytes)
            files.add(file)
            checkDone()
        }, bg)
        manager.openCamera(camId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                device = camera
                camera.createCaptureSession(listOf(preview.holder.surface, reader.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) { session = s; startPreview() }
                    override fun onConfigureFailed(s: CameraCaptureSession) { say("No se pudo configurar la cámara") }
                }, bg)
            }
            override fun onDisconnected(camera: CameraDevice) { camera.close() }
            override fun onError(camera: CameraDevice, error: Int) { camera.close(); say("Error de cámara $error") }
        }, bg)
    }

    private fun infinity(r: CaptureRequest.Builder) {
        r.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
        r.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
    }

    private fun startPreview() {
        val d = device ?: return
        val r = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
        r.addTarget(preview.holder.surface)
        if (astro) infinity(r) else r.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, darker())
        session?.setRepeatingRequest(r.build(), null, bg)
    }

    private fun shoot() {
        if (busy || session == null) return
        busy = true
        shutter.isEnabled = false
        shotTilt = tilt
        say(if (astro) "No toques el celular. Empieza en 3 s" else "Mantén firme el celular…")
        bg.postDelayed({ burst() }, if (astro) 3000L else 0L)
    }

    /** About -0.7 EV, to keep bright skies from burning out */
    private fun darker(): Int {
        val step = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)!!.toFloat()
        val range = info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)!!
        return if (step == 0f) 0 else range.clamp((-0.7f / step).roundToInt())
    }

    private fun burst() {
        val d = device ?: return done()
        val s = session ?: return done()
        files.clear()
        pending = if (astro) frames else 8
        capturing = true
        val r = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        r.addTarget(reader.surface)
        r.set(CaptureRequest.JPEG_QUALITY, 100.toByte())
        if (astro) {
            infinity(r)
            val ns = (seconds * 1e9).toLong()
            val isoRange = info.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            r.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            r.set(CaptureRequest.SENSOR_EXPOSURE_TIME, ns)
            r.set(CaptureRequest.SENSOR_FRAME_DURATION, ns)
            r.set(CaptureRequest.SENSOR_SENSITIVITY, isoRange?.clamp(iso) ?: iso)
            r.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        } else {
            r.set(CaptureRequest.CONTROL_AE_LOCK, true)
            r.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, darker())
            r.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
        }
        say("Capturando $pending fotos…")
        s.stopRepeating()
        s.captureBurst(List(pending) { r.build() }, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(s: CameraCaptureSession, q: CaptureRequest, f: CaptureFailure) {
                pending--
                checkDone()
            }
        }, bg)
    }

    private fun checkDone() {
        if (!capturing || files.size < pending) return
        capturing = false
        startPreview()
        try {
            if (files.isEmpty()) say("La cámara rechazó esa configuración") else {
                var used = files.size
                save(if (astro) Stacker.stack(files, true, { used = it }) { say(it) } else Hdr.merge(files) { say(it) })
                say("Guardada en Pictures/AstroCam ($used de ${files.size} fotos unidas)")
            }
        } catch (e: Throwable) {
            say("Error: ${e.message}")
        }
        done()
    }

    private fun save(source: Bitmap) {
        val turn = Matrix()
        turn.postRotate(((info.get(CameraCharacteristics.SENSOR_ORIENTATION)!! + shotTilt) % 360).toFloat())
        val bitmap = Bitmap.createBitmap(source, 0, 0, source.width, source.height, turn, true)
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "astro_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AstroCam")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
        contentResolver.openOutputStream(uri)!!.use { bitmap.compress(Bitmap.CompressFormat.JPEG, 97, it) }
    }
}
