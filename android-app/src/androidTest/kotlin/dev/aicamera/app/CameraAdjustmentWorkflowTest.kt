package dev.aicamera.app

import android.Manifest
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aicamera.core.*
import kotlinx.serialization.encodeToString
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class CameraAdjustmentWorkflowTest {
    private fun await(description: String, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + 20_000
        while (SystemClock.elapsedRealtime() < until) {
            if (condition()) return
            SystemClock.sleep(50)
        }
        fail("Timed out waiting for " + description)
    }

    private fun awaitPreview(scenario: ActivityScenario<CameraActivity>) {
        await("live preview") {
            var ready = false
            scenario.onActivity {
                ready = it.findViewById<View>(R.id.shutter).isEnabled &&
                    it.findViewById<PreviewView>(R.id.preview).previewStreamState.value == PreviewView.StreamState.STREAMING
            }
            ready
        }
    }

    private fun sendCommand(text: String) {
        onView(withId(R.id.assistant_input)).perform(replaceText(text))
        onView(withId(R.id.assistant_send)).perform(click())
    }

    private fun awaitUndo() = await("undo control") {
        runCatching { onView(withId(R.id.assistant_undo)).check(matches(isDisplayed())) }.isSuccess
    }

    /** Only the question and the scene-dependent brightness request should reach this HTTP fixture. */
    @Test fun directCommandChangesOnlyZoomThenUndoAndQuestionPreserveExposure() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.CAMERA)
        val profiles = ApiSettingsStore(app)
        val before = profiles.readProfiles()
        val intent = PhotographyIntentStore(app)
        val beforeIntent = intent.read()
        val provider = ProcessCameraProvider.getInstance(app).get(10, TimeUnit.SECONDS)
        val lens = provider.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA)
        val server = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 30_000 }
        val pool = Executors.newSingleThreadExecutor()
        val received = AtomicInteger()
        try {
            profiles.saveProfiles(PhotoModelProfiles(UserPhotoApi("http://127.0.0.1:${server.localPort}/v1", "fixture", "fixture")))
            ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
                awaitPreview(scenario)
                val zoom = checkNotNull(lens.zoomState.value)
                val ev = lens.exposureState
                val beforeZoom = zoom.zoomRatio
                val beforeEv = ev.exposureCompensationIndex
                val otherEv = if (beforeEv < ev.exposureCompensationRange.upper) beforeEv + 1 else beforeEv - 1
                assumeTrue("Camera needs 1.5× zoom and exposure compensation",
                    zoom.minZoomRatio <= 1.5f && zoom.maxZoomRatio >= 1.5f && abs(beforeZoom - 1.5f) > .02f &&
                        ev.isExposureCompensationSupported && ev.exposureCompensationRange.contains(otherEv))
                val offeredEv = otherEv * ev.exposureCompensationStep.toDouble()
                val responses = pool.submit {
                    for (round in 1..2) server.accept().use { socket ->
                        readRequest(socket)
                        received.incrementAndGet()
                        val result = PhotoAdvice(PhotoAssessment.REVISE, CoachActor.PHOTOGRAPHER, PhotoGoal.LIGHT,
                            "摄影建议第${round}轮", "local fixture", false, PhotoActions(exposureEv = offeredEv))
                        writeReply(socket, "fixture-$round", result)
                    }
                }
                onView(withId(R.id.ai_toggle)).perform(longClick())
                sendCommand("把变焦调到1.5×")
                awaitUndo()
                assertEquals(1.5f, checkNotNull(lens.zoomState.value).zoomRatio, .015f)
                assertEquals(beforeEv, lens.exposureState.exposureCompensationIndex)
                assertEquals("An exact request must not upload the viewfinder", 0, received.get())
                onView(withId(R.id.assistant_undo)).perform(click())
                await("zoom undo") { abs(checkNotNull(lens.zoomState.value).zoomRatio - beforeZoom) < .015f }
                awaitPreview(scenario)

                sendCommand("这张怎么拍？")
                await("suggestion awaiting the photographer") {
                    runCatching { onView(withId(R.id.apply_advice)).check(matches(isDisplayed())) }.isSuccess
                }
                assertEquals(1, received.get())
                assertEquals(beforeEv, lens.exposureState.exposureCompensationIndex)
                assertEquals(beforeZoom, checkNotNull(lens.zoomState.value).zoomRatio, .015f)

                sendCommand(if (otherEv > beforeEv) "帮我把画面调亮一点" else "帮我把画面调暗一点")
                await("requested brightness change") { lens.exposureState.exposureCompensationIndex == otherEv }
                awaitUndo()
                assertEquals(beforeZoom, checkNotNull(lens.zoomState.value).zoomRatio, .015f)
                responses.get(5, TimeUnit.SECONDS)
                assertEquals(2, received.get())
            }
        } finally {
            server.close()
            pool.shutdownNow()
            profiles.saveProfiles(before)
            intent.save(beforeIntent)
        }
    }

    /** The numeric zoom comes only from the user's command; both model replies omit it. */
    @Test fun mixedZoomAndWarmthApplyTogetherAndReportAnyUnchangedField() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.CAMERA)
        val profiles = ApiSettingsStore(app)
        val before = profiles.readProfiles()
        val intents = PhotographyIntentStore(app)
        val beforeIntent = intents.read()
        val pool = Executors.newSingleThreadExecutor()
        ServerSocket(0, 2, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 30_000
            try {
                profiles.saveProfiles(PhotoModelProfiles(UserPhotoApi("http://127.0.0.1:${server.localPort}/v1", "fixture", "fixture")))
                ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
                    awaitPreview(scenario)
                    val lens = ProcessCameraProvider.getInstance(app).get(10, TimeUnit.SECONDS)
                        .getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA)
                    val zoom = checkNotNull(lens.zoomState.value)
                    assumeTrue("Needs 1.5× and 2× zoom", zoom.minZoomRatio <= 1.5f &&
                        zoom.maxZoomRatio >= 2f && abs(zoom.zoomRatio - 2f) > .015f)
                    val initialEv = lens.exposureState.exposureCompensationIndex
                    val responses = pool.submit {
                        for (round in 1..2) server.accept().use { socket ->
                            readRequest(socket)
                            val warmthOnly = if (round == 1) PhotoActions(color = PhotoColor(temperature = .5, tint = .4)) else null
                            writeReply(socket, "mixed-$round", PhotoAdvice(PhotoAssessment.REVISE, CoachActor.PHOTOGRAPHER,
                                PhotoGoal.COLOR, "按当前光线拍摄", "fixture", false, warmthOnly))
                        }
                    }
                    onView(withId(R.id.ai_toggle)).perform(longClick())
                    sendCommand("变焦到999倍，画面再暖一点")
                    onView(withId(R.id.assistant_status)).check(matches(withText(containsString("当前镜头支持"))))

                    sendCommand("把变焦调到2倍，画面再暖一点")
                    await("combined zoom and warm receipt") { runCatching {
                        onView(withId(R.id.assistant_status)).check(matches(withText(containsString("+12%"))))
                        onView(withId(R.id.assistant_status)).check(matches(withText(containsString("→2×"))))
                    }.isSuccess }
                    assertEquals(2f, checkNotNull(lens.zoomState.value).zoomRatio, .015f)
                    assertEquals(initialEv, lens.exposureState.exposureCompensationIndex)
                    val photos = PhotoRepository.get(app)
                    val previous = photos.lastUri()
                    onView(withId(R.id.shutter)).perform(click())
                    await("published mixed capture") { !photos.busy && photos.lastUri()?.let { it != previous } == true }
                    assertEquals(PhotoColor(temperature = .12), checkNotNull(photos.latest()).edit.color)

                    onView(withId(R.id.ai_toggle)).perform(longClick())
                    sendCommand("把变焦调到1.5倍，画面再暖一点")
                    await("missing warmth disclosed alongside confirmed zoom") { runCatching {
                        onView(withId(R.id.assistant_status)).check(matches(withText(containsString("冷暖未调整"))))
                        onView(withId(R.id.assistant_status)).check(matches(withText(containsString("→1.5×"))))
                    }.isSuccess }
                    assertEquals(1.5f, checkNotNull(lens.zoomState.value).zoomRatio, .015f)
                    responses.get(5, TimeUnit.SECONDS)
                }
            } finally {
                pool.shutdownNow()
                profiles.saveProfiles(before)
                intents.save(beforeIntent)
            }
        }
    }

    @Test fun onlyLastAdjustmentCanBeUndoneAfterManualZoom() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.CAMERA)
        val profiles = ApiSettingsStore(app)
        val before = profiles.readProfiles()
        val intent = PhotographyIntentStore(app)
        val beforeIntent = intent.read()
        try {
            profiles.clear()
            val provider = ProcessCameraProvider.getInstance(app).get(10, TimeUnit.SECONDS)
            val lens = provider.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA)
            ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
                awaitPreview(scenario)
                val zoom = checkNotNull(lens.zoomState.value)
                val ev = lens.exposureState
                val originalEv = ev.exposureCompensationIndex
                val direction = if (originalEv + 2 <= ev.exposureCompensationRange.upper) 1 else -1
                assumeTrue("This lens needs two EV steps and variable zoom",
                    ev.isExposureCompensationSupported && ev.exposureCompensationRange.contains(originalEv + 2 * direction) &&
                        zoom.minZoomRatio <= 1.5f && zoom.maxZoomRatio >= 2f)
                onView(withId(R.id.ai_toggle)).perform(longClick())
                sendCommand("变焦到999倍，曝光加一档")
                onView(withId(R.id.assistant_status)).check(matches(withText(containsString("当前镜头支持"))))
                assertEquals("An invalid combo must leave EV unchanged", originalEv, lens.exposureState.exposureCompensationIndex)
                assertEquals(zoom.zoomRatio, checkNotNull(lens.zoomState.value).zoomRatio, .001f)
                listOf(1.5f, 1.8f).forEachIndexed { index, ratio ->
                    val requestedEv = originalEv + (index + 1) * direction
                    val step = ev.exposureCompensationStep
                    val target = android.util.Rational(requestedEv * step.numerator, step.denominator)
                    val number = if (target.denominator == 1) target.numerator.toString() else target.toString()
                    sendCommand("变焦调到${ratio}×，曝光补偿设为${number}EV")
                    await("hardware exposure and zoom, step ${index + 1}") {
                        abs(checkNotNull(lens.zoomState.value).zoomRatio - ratio) < .015f &&
                            lens.exposureState.exposureCompensationIndex == requestedEv
                    }
                    awaitUndo()
                    onView(withId(R.id.assistant_status)).check(matches(withText(containsString("${ratio}×"))))
                    onView(withId(R.id.assistant_status)).check(matches(withText(containsString("EV"))))
                }

                scenario.onActivity { camera ->
                    val wheel = camera.findViewById<ZoomWheelView>(R.id.zoom_wheel)
                    assertTrue(wheel.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null))
                }
                await("manual zoom override") { checkNotNull(lens.zoomState.value).zoomRatio > 1.85f }
                val manualZoom = checkNotNull(lens.zoomState.value).zoomRatio
                sendCommand("把变焦调到1.5×")
                onView(withId(R.id.assistant_status)).check(matches(withText(
                    app.getString(R.string.parameter_locked, app.getString(R.string.zoom)))))
                onView(withId(R.id.assistant_input)).check(matches(withText("把变焦调到1.5×")))
                assertEquals(manualZoom, checkNotNull(lens.zoomState.value).zoomRatio, .015f)
                awaitUndo()
                onView(withId(R.id.assistant_undo)).perform(click())
                val firstAdjustmentEv = originalEv + direction
                await("restore the first adjustment's EV") {
                    lens.exposureState.exposureCompensationIndex == firstAdjustmentEv
                }
                awaitPreview(scenario)
                onView(withId(R.id.assistant_status)).check(matches(withText(
                    containsString(app.getString(R.string.ai_adjustment_undone)))))
                onView(withId(R.id.assistant_undo)).check(matches(not(isDisplayed())))
                onView(withId(R.id.assistant_close)).perform(click())
                onView(withId(R.id.ai_toggle)).perform(longClick())
                onView(withId(R.id.assistant_undo)).check(matches(not(isDisplayed())))
                assertEquals(firstAdjustmentEv, lens.exposureState.exposureCompensationIndex)
                assertEquals(manualZoom, checkNotNull(lens.zoomState.value).zoomRatio, .015f)
            }
        } finally {
            profiles.saveProfiles(before)
            intent.save(beforeIntent)
        }
    }

    @Test fun viewfinderLetsUserReviewApplyAndUndoAnExposureSuggestion() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.CAMERA)
        val profiles = ApiSettingsStore(app)
        val before = profiles.readProfiles()
        val metrics = CameraMetrics.get(app)
        val wasRecording = metrics.enabled
        val strict = InstrumentationRegistry.getArguments().getString("requireStableScene") == "true"
        val responseId = "fixture-ev-" + java.util.UUID.randomUUID()
        val pool = Executors.newSingleThreadExecutor()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 20_000
            try {
                metrics.enable(true)
                profiles.saveProfiles(PhotoModelProfiles(UserPhotoApi("http://127.0.0.1:${server.localPort}/v1", "fixture", "fixture")))
                ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
                    awaitPreview(scenario)
                    val lens = ProcessCameraProvider.getInstance(app).get(10, TimeUnit.SECONDS)
                        .getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA)
                    val exposure = lens.exposureState
                    val originalIndex = exposure.exposureCompensationIndex
                    val nextIndex = if (originalIndex < exposure.exposureCompensationRange.upper) originalIndex + 1 else originalIndex - 1
                    assumeTrue(exposure.isExposureCompensationSupported && exposure.exposureCompensationRange.contains(nextIndex))
                    val reply = pool.submit {
                        server.accept().use { socket ->
                            readRequest(socket)
                            writeReply(socket, responseId, PhotoAdvice(PhotoAssessment.REVISE, CoachActor.PHOTOGRAPHER,
                                PhotoGoal.LIGHT, "略微调整人物曝光", "fixture", false,
                                PhotoActions(exposureEv = nextIndex * exposure.exposureCompensationStep.toDouble())))
                        }
                    }
                    onView(withId(R.id.ai_toggle)).perform(click())
                    await("inline EV proposal") {
                        runCatching { onView(withId(R.id.ai_feedback_text)).check(matches(withText(containsString("建议 EV")))) }.isSuccess
                    }
                    assertEquals(originalIndex, lens.exposureState.exposureCompensationIndex)
                    onView(withId(R.id.ai_feedback_action)).check(matches(withText(R.string.ai_apply))).perform(click())
                    var expired = false
                    await("camera readback or evidence rejection") {
                        scenario.onActivity { activity ->
                            val message = activity.findViewById<android.widget.TextView>(R.id.ai_feedback_text)
                            expired = message.isShown && message.text.toString() == app.getString(R.string.ai_expired)
                        }
                        expired || lens.exposureState.exposureCompensationIndex == nextIndex
                    }
                    scenario.onActivity { assertFalse(it.findViewById<View>(R.id.assistant_host).isShown) }
                    if (expired) {
                        // A live camera may change between shutter-ready, upload and a tap on Apply.
                        // Accept ONLY a measured scene mismatch for this fixture's own response.
                        // Other expiry reasons and driver failures are regressions.
                        await("this reply rejected specifically for changed pixels") {
                            val records = java.io.File(app.filesDir, "diagnostics").listFiles().orEmpty()
                                .filter { it.name.startsWith("performance-") && it.name.endsWith(".jsonl") }
                                .flatMap { file -> runCatching { file.readLines() }.getOrDefault(emptyList()) }
                                .mapNotNull { line -> runCatching { JSONObject(line) }.getOrNull() }
                            val frame = records.firstOrNull { it.optString("type") == "cloud_reply" &&
                                it.optString("responseId") == responseId }?.optString("frameId")
                            !frame.isNullOrEmpty() && records.any { it.optString("type") == "cloud_discard" &&
                                it.optString("frameId") == frame && it.optString("status") == "scene_changed" }
                        }
                        assertEquals(originalIndex, lens.exposureState.exposureCompensationIndex)
                        onView(withId(R.id.ai_feedback_action)).check(matches(withText(R.string.camera_chat)))
                        assertFalse("Stable imagefile input must apply and undo the proposed exposure", strict)
                        android.util.Log.i("CameraEvidenceTest", "changed scene: rejected, EV index $originalIndex")
                    } else {
                        await("inline undo") { runCatching {
                            onView(withId(R.id.ai_feedback_action)).check(matches(withText(R.string.camera_undo_short)))
                        }.isSuccess }
                        onView(withId(R.id.ai_feedback_action)).perform(click())
                        await("original EV restored") { lens.exposureState.exposureCompensationIndex == originalIndex }
                        android.util.Log.i("CameraEvidenceTest", "accepted: EV $originalIndex -> $nextIndex -> $originalIndex")
                    }
                    reply.get(5, TimeUnit.SECONDS)
                }
            } finally {
                metrics.enable(wasRecording)
                profiles.saveProfiles(before)
                pool.shutdownNow()
            }
        }
    }

    @Test fun oneTapGivesInlineAdviceAndShutterWorksWithComposerOpen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.CAMERA)
        val profiles = ApiSettingsStore(app)
        val before = profiles.readProfiles()
        val folder = if (InstrumentationRegistry.getArguments().getString("recordScreens") == "true")
            java.io.File(app.cacheDir, "camera-ui-review").apply { mkdirs() } else null
        val sizes = JSONObject()
        fun record(name: String) {
            if (folder == null) return
            instrumentation.waitForIdleSync()
            val image = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
            try { java.io.File(folder, "$name.png").outputStream().use {
                check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            } } finally { image.recycle() }
        }
        val pool = Executors.newSingleThreadExecutor()
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 25_000
            try {
                val reply = "摄影者向左半步，避开人物头后的树枝。"
                val first = pool.submit {
                    server.accept().use { socket ->
                        readRequest(socket)
                        writeReply(socket, "fixture-inline", PhotoAdvice(PhotoAssessment.REVISE,
                            CoachActor.PHOTOGRAPHER, PhotoGoal.COMPOSITION, reply, "fixture", false, null))
                    }
                }
                profiles.saveProfiles(PhotoModelProfiles(UserPhotoApi("http://127.0.0.1:${server.localPort}/v1","fixture-only","fixture")))
                ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
                    val landscape = InstrumentationRegistry.getArguments().getString("landscape") == "true"
                    if (landscape) {
                        scenario.onActivity { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                        await("landscape layout") {
                            var rotated = false
                            scenario.onActivity { rotated = it.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE }
                            rotated
                        }
                    }
                    await("streaming camera") { var ready = false; scenario.onActivity {
                        ready = it.findViewById<View>(R.id.shutter).isEnabled &&
                            it.findViewById<PreviewView>(R.id.preview).previewStreamState.value == PreviewView.StreamState.STREAMING
                    }; ready }
                    record("01-camera")
                    onView(withId(R.id.ai_toggle)).perform(longClick())
                    fun measure(key: String, maxDp: Int) = scenario.onActivity { activity ->
                        val panel = activity.findViewById<View>(R.id.assistant_host)
                        val shutter = activity.findViewById<View>(R.id.shutter)
                        val density = activity.resources.displayMetrics.density
                        val box = android.graphics.Rect()
                        val trigger = android.graphics.Rect()
                        assertTrue(panel.getGlobalVisibleRect(box) && shutter.getGlobalVisibleRect(trigger))
                        assertFalse("Panel covers shutter", android.graphics.Rect.intersects(box, trigger))
                        assertTrue("Assistant is too tall: " + box.height() / density, box.height() <= maxDp * density)
                        assertTrue("Shutter cannot take touches", shutter.isEnabled && shutter.hasWindowFocus())
                        sizes.put(key, box.height() / density.toDouble())
                        sizes.put("density", density.toDouble())
                        sizes.put("previewDp", activity.findViewById<View>(R.id.preview).height / density.toDouble())
                    }
                    measure("emptyDp", 72)
                    record("02-composer")
                    if (landscape) {
                        onView(withId(R.id.assistant_input)).perform(click())
                        var keyboardVisible = false
                        await("input above the landscape keyboard") {
                            scenario.onActivity { activity ->
                                val input = activity.findViewById<View>(R.id.assistant_input)
                                val insets = androidx.core.view.ViewCompat.getRootWindowInsets(input)
                                val keyboard = androidx.core.view.WindowInsetsCompat.Type.ime()
                                val rect = android.graphics.Rect()
                                keyboardVisible = insets?.isVisible(keyboard) == true && input.getGlobalVisibleRect(rect) &&
                                    rect.height() >= 40 * activity.resources.displayMetrics.density &&
                                    rect.bottom <= input.rootView.height - insets.getInsets(keyboard).bottom + 2
                            }
                            keyboardVisible
                        }
                        androidx.test.espresso.Espresso.closeSoftKeyboard()
                    }
                    onView(withId(R.id.assistant_close)).perform(click())
                    onView(withId(R.id.ai_toggle)).perform(click())
                    await("advice inside the viewfinder") { runCatching {
                        onView(withId(R.id.ai_feedback_text)).check(matches(withText(reply)))
                        onView(withId(R.id.ai_feedback_text)).check(matches(isDisplayed()))
                    }.isSuccess }
                    first.get(5, TimeUnit.SECONDS)
                    record("03-one-tap")
                    onView(withId(R.id.ai_feedback_action)).perform(click())
                    onView(withId(R.id.assistant_status)).check(matches(withText(reply)))
                    measure("replyDp", 120)
                    record("04-reply")
                    val repository = PhotoRepository.get(app)
                    val previous = repository.lastUri()
                    onView(withId(R.id.shutter)).perform(click())
                    await("published capture from assistant") { !repository.busy && repository.lastUri()?.let { it != previous } == true }
                    if (folder != null) java.io.File(folder,"sizes.json").writeText(sizes.toString(2))
                }
            } finally { pool.shutdownNow();profiles.saveProfiles(before) }
        }
    }

    @Test fun cannotJudgePlusOneEvDoesNotChangeExposureWithContinuousAutoApplyOn() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.CAMERA)
        val profiles = ApiSettingsStore(app)
        val savedProfiles = profiles.readProfiles()
        val worker = Executors.newSingleThreadExecutor()
        val provider = ProcessCameraProvider.getInstance(app).get(10, TimeUnit.SECONDS)
        val lens = provider.getCameraInfo(CameraSelector.DEFAULT_BACK_CAMERA)
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 30_000
            try {
                profiles.saveProfiles(PhotoModelProfiles(UserPhotoApi("http://127.0.0.1:${server.localPort}/v1", "fixture", "fixture")))
                ActivityScenario.launch(CameraActivity::class.java).use { scenario ->
                    awaitPreview(scenario)
                    val originalIndex = lens.exposureState.exposureCompensationIndex
                    val hint = "目前看不清主体，请移向有光的位置。"
                    val delivered = worker.submit {
                        server.accept().use { socket ->
                            readRequest(socket)
                            SystemClock.sleep(2_000)
                            writeReply(socket, "fixture-uncertain", PhotoAdvice(PhotoAssessment.CANNOT_JUDGE,
                                CoachActor.PHOTOGRAPHER, PhotoGoal.LIGHT, hint, "fixture", true, PhotoActions(exposureEv = 1.0)))
                        }
                    }
                    openAssistantPreferences()
                    onView(withText(R.string.ai_auto)).perform(click())
                    onView(withId(android.R.id.button1)).perform(click())
                    onView(withId(R.id.ai_toggle)).perform(longClick())
                    onView(withId(R.id.assistant_more)).perform(click())
                    onView(withText(R.string.ai_continuous))
                        .inRoot(androidx.test.espresso.matcher.RootMatchers.isPlatformPopup()).perform(click())
                    await("uncertain reply is shown as text only") { runCatching {
                        onView(withId(R.id.assistant_status)).check(matches(withText(hint)))
                    }.isSuccess }
                    delivered.get(5, TimeUnit.SECONDS)
                    scenario.onActivity { activity ->
                        assertFalse(activity.findViewById<View>(R.id.apply_advice)?.isShown == true)
                        assertFalse(activity.findViewById<View>(R.id.assistant_undo)?.isShown == true)
                        assertEquals(originalIndex, lens.exposureState.exposureCompensationIndex)
                    }
                }
            } finally {
                worker.shutdownNow()
                profiles.saveProfiles(savedProfiles)
            }
        }
    }

    private fun readRequest(socket: java.net.Socket) {
        socket.soTimeout = 10_000
        val input = DataInputStream(socket.getInputStream().buffered())
        // HTTP headers are ASCII; the JSON body is read separately as bytes.
        @Suppress("DEPRECATION")
        fun line() = checkNotNull(input.readLine())
        check(line() == "POST /v1/responses HTTP/1.1")
        var size = 0
        while (true) {
            val header = line()
            if (header.isEmpty()) break
            if (header.startsWith("Content-Length:", ignoreCase = true))
                size = header.substringAfter(':').trim().toInt()
        }
        check(size in 1..4_000_000)
        input.readFully(ByteArray(size))
    }

    private fun writeReply(socket: java.net.Socket, responseId: String, result: PhotoAdvice) {
        val output = JSONObject().put("type", "output_text").put("text", OpenAiPhotography.json.encodeToString(result))
        val bytes = JSONObject().put("status", "completed").put("id", responseId).put("model", "fixture")
            .put("output", JSONArray().put(JSONObject().put("content", JSONArray().put(output)))).toString().toByteArray()
        socket.getOutputStream().apply {
            write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            write(bytes); flush()
        }
    }

}
