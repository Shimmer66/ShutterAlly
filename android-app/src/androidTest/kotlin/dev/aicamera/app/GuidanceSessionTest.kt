package dev.aicamera.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Looper
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.aicamera.core.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Test-only responses exercise Android scheduling; these are not GPT or photography-quality tests. */
@RunWith(AndroidJUnit4::class)
class GuidanceSessionTest {
    private val instrumentation get()=InstrumentationRegistry.getInstrumentation()
    private fun main(action: () -> Unit)=instrumentation.runOnMainSync(action)
    private fun waitFor(latch: CountDownLatch) { assertTrue("Android session did not finish",latch.await(15,TimeUnit.SECONDS)) }
    private val api=UserPhotoApi("https://user-supplied.example/v1","instrumentation-placeholder","user-model")
    private val advice=PhotoAdvice(PhotoAssessment.REVISE,CoachActor.SUBJECT,PhotoGoal.BODY,"请对方稍微侧身","test fixture",false,null)
    private fun reply(input: PhotoAnalysisInput)=PhotoAdviceEnvelope(input.context,input.sequence,input.frameId,input.sourceNs,
        "test-fixture","fixture-response",1,100,20,advice)
    private fun snapshot(zoom: Double=1.0)=GuidanceSession.Snapshot(
        Bitmap.createBitmap(64,48,Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(100,130,160)) },
        SystemClock.elapsedRealtimeNanos(),PhotoCapabilities(1.0,4.0,-3,3,1.0,true,"back"),
        PhotoCameraState(zoomRatio=zoom),PhotoIntent(),if (zoom>1) setOf(PhotoControl.ZOOM) else emptySet())
    private class Listener : GuidanceSession.Listener {
        val replies=CopyOnWriteArrayList<PhotoAdviceEnvelope>()
        val labels=CopyOnWriteArrayList<Int>()
        val arrived=CountDownLatch(1)
        override fun state(label: Int) { assertEquals(Looper.getMainLooper(),Looper.myLooper()); labels+=label }
        override fun advice(reply: PhotoAdviceEnvelope) { assertEquals(Looper.getMainLooper(),Looper.myLooper()); replies+=reply; arrived.countDown() }
    }
    @Test fun explicitAnalysisStopsAfterOneRealResponseWithoutEnablingContinuousGuidance() {
        val listener=Listener();val calls=AtomicInteger();val snapshots=AtomicInteger()
        lateinit var session: GuidanceSession
        main { session=GuidanceSession({ snapshots.incrementAndGet();snapshot() },listener) { object: PhotoAnalyzer {
            override fun cancel() {}
            override fun analyze(api: UserPhotoApi,request: PhotoAnalysisInput,jpeg: ByteArray,previous: Pair<PhotoAdvice,ByteArray>?): PhotoAdviceEnvelope {
                calls.incrementAndGet();return reply(request)
            }
        } };session.configure(api);session.requestOnce() }
        try {
            waitFor(listener.arrived)
            main { assertFalse(session.enabled());assertFalse(session.continuous()) }
            assertEquals("One tap should use the first available frame",1,snapshots.get())
            SystemClock.sleep(2200);assertEquals(1,calls.get())
        } finally { main { session.close() } }
    }
    @Test fun delayedParameterReplyNeedsTheSameSceneAtExecution() {
        fun runCase(changeScene: Boolean) {
            val entered = CountDownLatch(1)
            val returned = CountDownLatch(1)
            val sends = AtomicInteger()
            var color = Color.rgb(175, 184, 190)
            lateinit var session: GuidanceSession
            val result = AtomicReference<Boolean>()
            val listener = object : GuidanceSession.Listener {
                override fun state(label: Int) {}
                override fun advice(reply: PhotoAdviceEnvelope) {
                    result.set(session.sceneStillMatches(reply, reply.sourceNs + 8_000_000_000L))
                    returned.countDown()
                }
            }
            main {
                session = GuidanceSession({ snapshot().also { it.bitmap.eraseColor(color) } }, listener) {
                    object : PhotoAnalyzer {
                        override fun cancel() {}
                        override fun analyze(api: UserPhotoApi, request: PhotoAnalysisInput, jpeg: ByteArray,
                                             previous: Pair<PhotoAdvice, ByteArray>?): PhotoAdviceEnvelope {
                            sends.incrementAndGet()
                            entered.countDown()
                            SystemClock.sleep(2_000)
                            return reply(request).copy(advice = advice.copy(actions = PhotoActions(exposureEv = 1.0)))
                        }
                    }
                }
                session.configure(api)
                session.requestOnce()
            }
            try {
                waitFor(entered)
                if (changeScene) main { color = Color.rgb(45, 51, 58) }
                waitFor(returned)
                assertEquals(!changeScene, result.get())
                assertEquals("The evidence check must stay on the phone", 1, sends.get())
            } finally { main { session.close() } }
        }
        runCase(false)
        runCase(true)
    }

    @Test fun continuousUncertainReplyEvenFromCustomAnalyzerCannotApplyExposure() {
        val listener = Listener()
        val uncertain = advice.copy(assessment = PhotoAssessment.CANNOT_JUDGE, needsDetail = true,
            actions = PhotoActions(exposureEv = 1.0))
        lateinit var session: GuidanceSession
        main {
            session = GuidanceSession({ snapshot() }, listener) {
                object : PhotoAnalyzer {
                    override fun cancel() {}
                    override fun analyze(api: UserPhotoApi, request: PhotoAnalysisInput, jpeg: ByteArray,
                                         previous: Pair<PhotoAdvice, ByteArray>?) = reply(request).copy(advice = uncertain)
                }
            }
            session.configure(api)
            session.start()
        }
        try {
            waitFor(listener.arrived)
            val result = listener.replies.single()
            assertEquals(uncertain.copy(actions = null), result.advice)
            main { assertFalse(session.sceneStillMatches(result, result.sourceNs + 8_000_000_000L)) }
        } finally { main { session.close() } }
    }

    @Test fun unconfiguredSessionCannotSampleOrCallAnAnalyzer() {
        val calls=AtomicInteger(); val listener=Listener()
        lateinit var session: GuidanceSession
        main { session=GuidanceSession({ calls.incrementAndGet();snapshot() },listener);session.configure(null);session.start() }
        try {
            SystemClock.sleep(1000);assertEquals(0,calls.get());assertTrue(listener.replies.isEmpty())
            assertTrue(listener.labels.contains(R.string.ai_unconfigured))
        } finally { main { session.close() } }
    }
    @Test fun actualJpegIsPreparedOffMainAndReplyRetainsTheSourceIdentity() {
        val listener=Listener(); val requests=CopyOnWriteArrayList<PhotoAnalysisInput>()
        lateinit var session: GuidanceSession
        main { session=GuidanceSession({ snapshot() },listener) { object : PhotoAnalyzer {
            override fun cancel() {}
            override fun analyze(api: UserPhotoApi,request: PhotoAnalysisInput,jpeg: ByteArray,previous: Pair<PhotoAdvice,ByteArray>?): PhotoAdviceEnvelope {
                check(Looper.myLooper()!=Looper.getMainLooper())
                val image=checkNotNull(BitmapFactory.decodeByteArray(jpeg,0,jpeg.size))
                check(image.width==request.width && image.height==request.height);image.recycle()
                check(previous==null); requests+=request; return reply(request)
            }
        } };session.configure(api);session.start() }
        try {
            waitFor(listener.arrived);assertEquals(1,requests.size)
            assertEquals(requests.single().frameId,listener.replies.single().frameId)
            assertEquals(requests.single().sourceNs,listener.replies.single().sourceNs)
        } finally { main { session.close() } }
    }
    @Test fun manualOverrideRejectsAnOldFailureAndOnlyShowsTheNewControlRevision() {
        val listener=Listener();val entered=CountDownLatch(1);val release=CountDownLatch(1)
        val calls=AtomicInteger();val cancels=AtomicInteger();var zoom=1.0
        lateinit var session: GuidanceSession
        main { session=GuidanceSession({ snapshot(zoom) },listener) { object : PhotoAnalyzer {
            override fun cancel() { cancels.incrementAndGet() }
            override fun analyze(api: UserPhotoApi,request: PhotoAnalysisInput,jpeg: ByteArray,previous: Pair<PhotoAdvice,ByteArray>?): PhotoAdviceEnvelope {
                if (calls.incrementAndGet()==1) {
                    entered.countDown();check(release.await(10,TimeUnit.SECONDS));throw java.io.IOException("test-only late failure")
                }
                check(request.current.zoomRatio==2.0 && PhotoControl.ZOOM in request.manualLocks)
                return reply(request)
            }
        } };session.configure(api);session.start() }
        try {
            waitFor(entered);main { zoom=2.0;session.invalidate(controls=true) };release.countDown()
            waitFor(listener.arrived)
            assertEquals(1,listener.replies.size);assertTrue(listener.replies.single().context.controlRevision>0)
            assertFalse(listener.labels.contains(R.string.ai_network_error));assertTrue(cancels.get()>0)
        } finally { release.countDown();main { session.close() } }
    }
    @Test fun closingSessionIgnoresTheInFlightResponseEvenIfTransportCannotCancelIt() {
        val listener=Listener();val entered=CountDownLatch(1);val release=CountDownLatch(1);val finished=CountDownLatch(1)
        val worker=AtomicReference<Thread>()
        lateinit var session: GuidanceSession
        main { session=GuidanceSession({ snapshot() },listener) { object : PhotoAnalyzer {
            override fun cancel() {}
            override fun analyze(api: UserPhotoApi,request: PhotoAnalysisInput,jpeg: ByteArray,previous: Pair<PhotoAdvice,ByteArray>?): PhotoAdviceEnvelope {
                worker.set(Thread.currentThread());entered.countDown();check(release.await(10,TimeUnit.SECONDS));finished.countDown();return reply(request)
            }
        } };session.configure(api);session.start() }
        try {
            waitFor(entered);main { session.close() };release.countDown();waitFor(finished)
            worker.get().join(10000);assertFalse(worker.get().isAlive)
            instrumentation.waitForIdleSync();assertTrue(listener.replies.isEmpty())
        } finally { release.countDown();main { session.close() } }
    }
    @Test fun pausedParameterApplicationKeepsHistoryForTheNextActualFrame() {
        val first=CountDownLatch(1);val second=CountDownLatch(1);val calls=AtomicInteger()
        var zoom=1.0
        lateinit var session: GuidanceSession
        val listener=object : GuidanceSession.Listener {
            override fun state(label: Int) {}
            override fun advice(reply: PhotoAdviceEnvelope) {
                if (first.count>0) { session.suspend(true,preservePrevious=true);first.countDown() }
                else second.countDown()
            }
        }
        main { session=GuidanceSession({ snapshot(zoom) },listener) { object : PhotoAnalyzer {
            override fun cancel() {}
            override fun analyze(api: UserPhotoApi,request: PhotoAnalysisInput,jpeg: ByteArray,previous: Pair<PhotoAdvice,ByteArray>?): PhotoAdviceEnvelope {
                if (calls.incrementAndGet()==1) check(previous==null)
                else {
                    check(previous?.first==advice && previous.second.isNotEmpty())
                    check(request.current.zoomRatio==2.0 && request.context.controlRevision>0)
                }
                return reply(request)
            }
        } };session.configure(api);session.start() }
        try {
            waitFor(first);main { session.refresh() }
            SystemClock.sleep(3000);assertEquals(1,calls.get())
            main { zoom=2.0;session.suspend(false) };waitFor(second)
            assertEquals(2,calls.get())
        } finally { main { session.close() } }
    }
    @Test fun mainThreadDelayDoesNotLetAnEarlierTickSupersedeAQueuedReply() {
        val listener=Listener();val entered=CountDownLatch(1);val release=CountDownLatch(1);val calls=AtomicInteger()
        lateinit var session: GuidanceSession
        main { session=GuidanceSession({ snapshot() },listener) { object : PhotoAnalyzer {
            override fun cancel() {}
            override fun analyze(api: UserPhotoApi,request: PhotoAnalysisInput,jpeg: ByteArray,previous: Pair<PhotoAdvice,ByteArray>?): PhotoAdviceEnvelope {
                calls.incrementAndGet();entered.countDown();check(release.await(10,TimeUnit.SECONDS));return reply(request)
            }
        } };session.configure(api);session.start() }
        try {
            waitFor(entered)
            // Make the existing tick due first, then enqueue the reply while main is still busy.
            main { SystemClock.sleep(1300);release.countDown();SystemClock.sleep(900) }
            waitFor(listener.arrived)
            assertEquals(1,calls.get());assertFalse(listener.labels.contains(R.string.ai_expired))
        } finally { release.countDown();main { session.close() } }
    }
    @Test fun changedPhotographyIntentRejectsOldSuccessAndReachesTheNextRequest() {
        val listener=Listener();val entered=CountDownLatch(1);val release=CountDownLatch(1);val calls=AtomicInteger()
        var requestText="自然人像"
        lateinit var session: GuidanceSession
        main { session=GuidanceSession({ snapshot().copy(intent=PhotoIntent(request=requestText)) },listener) { object : PhotoAnalyzer {
            override fun cancel() {}
            override fun analyze(api: UserPhotoApi,request: PhotoAnalysisInput,jpeg: ByteArray,previous: Pair<PhotoAdvice,ByteArray>?): PhotoAdviceEnvelope {
                if (calls.incrementAndGet()==1) { entered.countDown();check(release.await(10,TimeUnit.SECONDS)) }
                else check(request.intent.request=="逆光，人物亮一点" && request.context.intentRevision>0)
                return reply(request)
            }
        } };session.configure(api);session.start() }
        try {
            waitFor(entered);main { requestText="逆光，人物亮一点";session.invalidate(intent=true) };release.countDown()
            waitFor(listener.arrived)
            assertEquals(1,listener.replies.size);assertTrue(listener.replies.single().context.intentRevision>0)
        } finally { release.countDown();main { session.close() } }
    }
}
