package dev.aicamera.app

import dev.aicamera.core.PhotoActions
import dev.aicamera.core.PhotoCameraState
import dev.aicamera.core.PhotoCapabilities
import dev.aicamera.core.PhotoColor
import org.junit.Assert.*
import org.junit.Test

class CameraAdjustmentCommandTest {
    private val state = PhotoCameraState(2.0, 0, PhotoColor(tint = .25, saturation = .9))
    private val caps = PhotoCapabilities(1.0, 4.0, -6, 6, 1.0/3, false, "back")
    private val proposal = PhotoActions(3.0, 2.0/3, PhotoColor(temperature = .6, contrast = 1.2))

    @Test fun directBrightnessAndColorInstructionsTouchOnlyTheNamedParameters() {
        val command = requireNotNull(CameraAdjustmentCommand.parse("保持现在的构图，人物亮一点，色调自然偏暖。"))
        assertEquals(PhotoActions(exposureEv = 1.0/3, color = state.color.copy(temperature = .6)),
            command.select(proposal, state, caps))
        val brightness = requireNotNull(CameraAdjustmentCommand.parse("请帮我把画面调亮一点"))
        assertEquals(PhotoActions(exposureEv = 1.0/3), brightness.select(proposal, state, caps))
        assertNull(brightness.select(PhotoActions(exposureEv = -1.0), state, caps))
        val highlights = requireNotNull(CameraAdjustmentCommand.parse("把高光压低一点"))
        assertEquals(state.color.copy(highlights = -.12),
            highlights.select(PhotoActions(color = PhotoColor(highlights = -.5, saturation = 1.8)), state, caps)?.color)
    }

    @Test fun explicitNumericTargetsTakePriorityOverDifferentModelSuggestions() {
        val command = requireNotNull(CameraAdjustmentCommand.parse("变焦调到 1.5×，曝光设为 +1 EV"))
        assertEquals(PhotoActions(1.5, 1.0), command.select(proposal, state, caps))
    }

    @Test fun mixedCommandUsesIndependentNumericAndModelFields() {
        val current = state.copy(zoomRatio = 1.0)
        val mixed = requireNotNull(CameraAdjustmentCommand.parse("把变焦调到2倍，画面再暖一点"))
        val warmthOnly = PhotoActions(color = PhotoColor(temperature = .65, tint = -.8))
        val result = mixed.resolve(warmthOnly, current, caps)
        assertEquals(PhotoActions(2.0, color = current.color.copy(temperature = .12)), result.actions)
        assertTrue(result.unadjusted.isEmpty())
        assertNull(mixed.exactTargets(current, caps))
        assertEquals(PhotoActions(2.0), mixed.numericTargets(current, caps))

        for (proposal in listOf(null, PhotoActions(exposureEv = 1.0), PhotoActions(color = PhotoColor(temperature = -.5)))) {
            val partial = mixed.resolve(proposal, current, caps)
            assertEquals(PhotoActions(2.0), partial.actions)
            assertEquals(listOf("冷暖"), partial.unadjusted)
        }
    }

    @Test fun mixedRelativeEvSurvivesMissingEvAndUnsupportedNumericTargetRemainsVisibleToValidation() {
        val current = state.copy(exposureIndex = -1)
        val mixed = requireNotNull(CameraAdjustmentCommand.parse("曝光加半档，画面再暖一点"))
        val result = mixed.resolve(PhotoActions(color = PhotoColor(temperature = .3)), current, caps)
        val actions = requireNotNull(result.actions)
        assertEquals(1.0 / 6, actions.exposureEv!!, 1e-9)
        assertEquals(.12, actions.color!!.temperature, 1e-9)

        val invalid = requireNotNull(CameraAdjustmentCommand.parse("切到99倍，画面再暖一点"))
        val combined = invalid.resolve(proposal.copy(zoomRatio = null), current, caps).actions!!
        assertEquals(99.0, combined.zoomRatio!!, 0.0)
        assertFalse(dev.aicamera.core.PhotoActionRules.permitted(combined, caps, emptySet()))
        assertFalse(dev.aicamera.core.PhotoActionRules.permitted(actions, caps,
            setOf(dev.aicamera.core.PhotoControl.EXPOSURE)))
    }

    @Test fun askingNegatingQuotingOrMakingAnAmbiguousRequestDoesNotAuthorizeExecution() {
        listOf("", "分析当前画面", "帮我看看怎么拍", "要不要提亮人物", "调亮一点？", "帮我调亮一点好吗",
            "不要调亮一点", "他说“帮我调亮一点”", "拍完以后帮我调亮一点", "亮一点，如果合适的话",
            "保持2×，变焦调到3×", "帮我调暖并调冷一点", "虚化背景", "把ISO调低")
            .forEach { assertNull(it, CameraAdjustmentCommand.parse(it)) }
    }

    @Test fun fractionsFullWidthAndRelativeStopsUseTheCurrentExposure() {
        // The lens is already one third of a stop below zero.
        val metered = state.copy(exposureIndex = -1)
        fun exact(text: String) = requireNotNull(CameraAdjustmentCommand.parse(text)).exactTargets(metered, caps)
        assertEquals(PhotoActions(1.5, 1.0/3), exact("变焦调到１.５×，曝光补偿设为＋１／３ EV"))
        assertEquals(PhotoActions(exposureEv = -2.0/3), exact("EV −⅔"))
        assertEquals(2.0/3, exact("曝光加一档")!!.exposureEv!!, 1e-9)
        assertEquals(PhotoActions(exposureEv = -2.0/3), exact("变焦别动，但曝光降低三分之一档"))
        assertEquals(PhotoActions(2.0), exact("切回两倍"))
        // Let the execution layer distinguish unchanged from unsupported.
        assertEquals(PhotoActions(2.0), exact("镜头调到2倍，其他不变"))
        assertEquals(PhotoActions(50.0), exact("镜头切到50倍"))
        assertNull(CameraAdjustmentCommand.parse("曝光设为+1/0 EV"))
    }

    @Test fun directionsRespectCommonWordOrderAndPreserveClauses() {
        fun apply(text: String) = requireNotNull(CameraAdjustmentCommand.parse(text)).select(proposal, state, caps)
        assertEquals(PhotoActions(exposureEv = 1.0/3), apply("把脸提亮点，构图别动，颜色不要改"))
        assertEquals(PhotoActions(zoomRatio = 2.0 * 1.15), apply("帮我把镜头拉近一些"))
        assertNull(apply("拉远一点"))
        val protected = apply("自动调参，但不要动构图，颜色保持不变")
        assertEquals(PhotoActions(exposureEv = 2.0/3), protected)
        val light = requireNotNull(CameraAdjustmentCommand.parse("提亮人物一点"))
        assertNull(light.exactTargets(state, caps))
        val mixed = requireNotNull(CameraAdjustmentCommand.parse("切到1.5倍，然后调暖一些"))
        assertNull(mixed.exactTargets(state, caps))
        assertEquals(PhotoActions(1.5, color = state.color.copy(temperature = .12)), mixed.select(proposal, state, caps))
    }

    @Test fun conflictingUnsupportedAndAmbiguousClausesCannotMoveTheCamera() {
        listOf("不要动色温，但色调暖一点", "把曝光补偿设为+1/3，再把ISO调到100",
            "能不能把曝光加半档", "2倍会更好吗", "变焦到1.5倍还是2倍", "别动镜头",
            "保持亮度不变，曝光加一档", "自动调参，其他不动", "画面亮一点，背景不要过曝",
            "不要改成2倍，调亮一点", "保持2×，拉近一些", "把暖色调得自然好看")
            .forEach { assertNull(it, CameraAdjustmentCommand.parse(it)) }
    }
    @Test fun smallExposureUsesOneRealClickAndStopsAtLensLimits() {
        val brighten = requireNotNull(CameraAdjustmentCommand.parse("稍微提亮人脸"))
        val darker = requireNotNull(CameraAdjustmentCommand.parse("把画面压暗一些"))
        val metered = state.copy(exposureIndex = 2)
        for (target in listOf(2.0/3 + .001, 2.0)) {
            assertEquals(1.0, brighten.select(PhotoActions(exposureEv = target), metered, caps)!!.exposureEv!!, 1e-9)
        }
        assertEquals(1.0/3, darker.select(PhotoActions(exposureEv = -1.5), metered, caps)!!.exposureEv!!, 1e-9)
        assertNull(brighten.select(PhotoActions(exposureEv = 0.0), metered, caps))
        assertNull(brighten.select(PhotoActions(zoomRatio = 3.0), metered, caps))
        assertNull(brighten.select(PhotoActions(exposureEv = 2.1), state.copy(exposureIndex = 6), caps))
        assertNull(brighten.select(PhotoActions(exposureEv = 1.0), state, caps.copy(exposureStep = 0.0)))
    }

    @Test fun scopedSmallChangesCapEachUnitButExactAndUnqualifiedCommandsKeepTheirTargets() {
        val scoped = requireNotNull(CameraAdjustmentCommand.parse("拉远一点，同时对比度调高一些"))
        val offered = PhotoActions(1.0, 2.0, PhotoColor(contrast = 1.5, temperature = 1.0))
        val result = scoped.select(offered, state, caps)!!
        assertEquals(2.0 / 1.15, result.zoomRatio!!, 1e-9)
        assertEquals(state.color.copy(contrast = 1.12), result.color)
        assertNull(result.exposureEv)
        val nearMinimum = state.copy(zoomRatio = 1.04)
        assertEquals(1.0, scoped.select(offered, nearMinimum, caps)!!.zoomRatio!!, 1e-9)
        val subtle = offered.copy(zoomRatio = 1.99, color = PhotoColor(contrast = 1.01))
        assertEquals(PhotoActions(1.99, color = state.color.copy(contrast = 1.01)), scoped.select(subtle, state, caps))
        val direct = requireNotNull(CameraAdjustmentCommand.parse("调亮画面，调暖画面，拉近镜头"))
        assertEquals(PhotoActions(3.0, 2.0/3, state.color.copy(temperature = .6)), direct.select(proposal, state, caps))
        val numeric = requireNotNull(CameraAdjustmentCommand.parse("稍微把变焦调到3倍，曝光加一档"))
        assertEquals(PhotoActions(3.0, 1.0), numeric.exactTargets(state, caps))
    }

}
