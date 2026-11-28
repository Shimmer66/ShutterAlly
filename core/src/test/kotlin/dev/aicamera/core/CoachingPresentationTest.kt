package dev.aicamera.core

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class CoachingPresentationTest {
    @Test fun `all pose instructions address the photographer while identifying who moves`() {
        for (template in PoseCatalog.templates) {
            val session = CoachingSession(NanoClock { 0 }, CaptureDevice {}, ContextVersion("cam",1,1), templateId=template.id)
            val state = session.snapshot()
            val screen = CoachingPresenter.present(state)
            assertEquals(CoachActor.PHOTOGRAPHER, state.cue!!.recipient)
            assertEquals(CoachActor.PHOTOGRAPHER, screen.recipient)
            assertEquals(CoachActor.SUBJECT, screen.actionActor)
            assertEquals("指导对方", screen.role)
            assertTrue(screen.text.startsWith("请对方"), template.id)
        }
    }

    @Test fun `stale and canceled screens have no surviving action label`() {
        val base = CoachSnapshot(ContextVersion("cam",1,1),"natural-turn",ExpressionGoal.NEUTRAL,
            CoachPhase.WAITING,"STALE",null)
        val stale = CoachingPresenter.present(base)
        assertNull(stale.role);assertEquals("等待画面",stale.text)
        val paused = CoachingPresenter.present(base.copy(phase=CoachPhase.PAUSED,reason="CANCELED"))
        assertNull(paused.role);assertEquals("已取消",paused.text)
    }
}
