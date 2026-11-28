package dev.aicamera.app

import dev.aicamera.core.PhotoActions
import dev.aicamera.core.PhotoCameraState
import dev.aicamera.core.PhotoCapabilities
import java.text.Normalizer

/** Permissions from one submitted message. Every clause must have a known photographic meaning. */
internal class CameraAdjustmentCommand private constructor(private val changes: Map<Parameter, Change>) {
    private enum class Parameter(val label: String) {
        EXPOSURE("曝光"), ZOOM("变焦"), TEMPERATURE("冷暖"), TINT("色调"), SATURATION("饱和度"),
        CONTRAST("对比度"), HIGHLIGHTS("高光"), SHADOWS("阴影")
    }
    data class Selection(val actions: PhotoActions?, val unadjusted: List<String>)

    private data class Change(val parameter: Parameter, val direction: Int = 0, val amount: Double? = null,
                              val relative: Boolean = false, val slight: Boolean = false) {
        fun exact(current: Double): Double? = amount?.let { if (relative) current + it else it }

        fun select(proposed: Double?, current: Double, caps: PhotoCapabilities): Double? {
            // The photographer supplies an exact value; only qualitative changes require a model value.
            exact(current)?.let { return it }
            val target = proposed ?: return null
            if (target == current || direction != 0 && (target - current) * direction <= 0) return null
            if (!slight) return target

            val limited = when (parameter) {
                Parameter.EXPOSURE -> {
                    val step = caps.exposureStep
                    if (step <= 0) return null
                    (current + direction * step).coerceIn(caps.minExposureIndex * step, caps.maxExposureIndex * step)
                }
                Parameter.ZOOM -> target.coerceIn(current / 1.15, current * 1.15).coerceIn(caps.minZoom, caps.maxZoom)
                else -> target.coerceIn(current - .12, current + .12)
            }
            return limited.takeIf { (it - current) * direction > 0 }
        }
    }

    val fullyNumeric get() = changes.values.all { it.amount != null }

    fun numericTargets(state: PhotoCameraState, caps: PhotoCapabilities): PhotoActions? =
        PhotoActions(
            zoomRatio = changes[Parameter.ZOOM]?.exact(state.zoomRatio),
            exposureEv = changes[Parameter.EXPOSURE]?.exact(state.exposureIndex * caps.exposureStep)
        ).takeUnless { it.empty }

    /** The caller checks locks, range and actual lens step before applying any numeric target. */
    fun exactTargets(state: PhotoCameraState, caps: PhotoCapabilities): PhotoActions? =
        if (fullyNumeric) numericTargets(state, caps) else null

    fun select(actions: PhotoActions?, state: PhotoCameraState, caps: PhotoCapabilities): PhotoActions? =
        resolve(actions, state, caps).actions

    fun resolve(actions: PhotoActions?, state: PhotoCameraState, caps: PhotoCapabilities): Selection {
        val mixed = changes.values.any { it.amount != null } && changes.values.any { it.amount == null }
        val unadjusted = mutableListOf<String>()
        fun choose(parameter: Parameter, proposed: Double?, current: Double): Double? {
            val change = changes[parameter] ?: return null
            val selected = change.select(proposed, current, caps)
            if (mixed && change.amount == null && selected == null) unadjusted += parameter.label
            return selected
        }

        val zoom = choose(Parameter.ZOOM, actions?.zoomRatio, state.zoomRatio)
        val ev = choose(Parameter.EXPOSURE, actions?.exposureEv, state.exposureIndex * caps.exposureStep)
        val original = state.color
        val proposed = actions?.color
        val color = if (changes.keys.none { it in colorParameters }) null else original.copy(
            temperature = choose(Parameter.TEMPERATURE, proposed?.temperature, original.temperature) ?: original.temperature,
            tint = choose(Parameter.TINT, proposed?.tint, original.tint) ?: original.tint,
            saturation = choose(Parameter.SATURATION, proposed?.saturation, original.saturation) ?: original.saturation,
            contrast = choose(Parameter.CONTRAST, proposed?.contrast, original.contrast) ?: original.contrast,
            highlights = choose(Parameter.HIGHLIGHTS, proposed?.highlights, original.highlights) ?: original.highlights,
            shadows = choose(Parameter.SHADOWS, proposed?.shadows, original.shadows) ?: original.shadows
        ).takeUnless { it == original }
        return Selection(PhotoActions(zoom, ev, color).takeUnless { it.empty }, unadjusted)
    }

    companion object {
        private val spaces = Regex("\\s+")
        private val clauses = Regex("(?:[,、;。]|并且|然后|同时|但是|但|并)+")
        private val prefix = Regex("^(?:请你|麻烦你|请|麻烦|帮我|给我|直接|稍微|稍稍|再|把|将|让|只)+")
        private const val small = "(?:一点点|一些|一点|点儿|点|些)?"
        private const val subject = "(?:人物|人像|人脸|脸部|脸|主体|画面|照片|整体|曝光|亮度)"
        private const val colorSubject = "(?:画面|照片|整体|色调|色温|颜色|肤色)"
        private const val modifier = "(?:再|稍微|稍稍|更)?"
        private val light = Regex("(?:$subject)?$modifier(?:调得|调|提|压)?(亮|暗)$small")
        private val lightFirst = Regex("(?:提|调|压)(亮|暗)$subject$small")
        private val temperature = Regex("(?:$colorSubject)?(?:自然)?$modifier(?:调得|偏|调)?(暖|冷)$small")
        private val temperatureFirst = Regex("调(暖|冷)$colorSubject$small")
        private val zoomDirection = Regex("(?:镜头|画面|变焦)?$modifier(拉近|拉远|放大|缩小)(?:镜头|画面)?$small")

        private const val digits = "(?:[0-9]+(?:[.][0-9]+)?|[.][0-9]+)"
        private const val unitNumber = "(?:$digits(?:/[0-9]+)?|三分之一|三分之二|半|一|两|二|三)"
        private const val setTo = "(?:设置为|设为|设到|调为|调到|调至|改为|改成|改到|换成|换到|切到|切回|切换到|回到|拉到|放大到|缩小到|加到|降到|到)"
        private const val exposure = "(?:曝光补偿|曝光|EV)"
        private val zoom = Regex("(?:变焦|焦距|镜头|倍率|画面)?(?:$setTo)?($unitNumber)(?:×|x|倍)", RegexOption.IGNORE_CASE)
        private val ev = Regex("$exposure(?:$setTo)?([+-]?$unitNumber)(?:EV|[档挡])?", RegexOption.IGNORE_CASE)
        private val evRelative = Regex("(?:$exposure)?$modifier(加|增加|提高|提亮|减|减少|降低|压暗)($unitNumber)(?:[档挡]|EV)(?:曝光)?", RegexOption.IGNORE_CASE)
        private val spokenNumbers = mapOf("三分之一" to 1.0 / 3, "三分之二" to 2.0 / 3, "半" to .5,
            "一" to 1.0, "两" to 2.0, "二" to 2.0, "三" to 3.0)
        private val exposureIncrease = setOf("加", "增加", "提高", "提亮")
        private val levels = mapOf("曝光" to Parameter.EXPOSURE, "曝光补偿" to Parameter.EXPOSURE, "饱和度" to Parameter.SATURATION, "对比度" to Parameter.CONTRAST,
            "高光" to Parameter.HIGHLIGHTS, "阴影" to Parameter.SHADOWS, "亮度" to Parameter.EXPOSURE)
        private val increase = setOf("提高", "调高", "增加", "提升", "提亮", "拉高", "拉亮", "高")
        private val decrease = setOf("降低", "调低", "减少", "压低", "压暗", "拉低", "低")
        private val degreeSuffix = Regex("$small$")
        private val adjustment = setOf("调一下", "调一下参数", "调整一下参数", "自动调参", "自动调整相机参数", "自动调一下参数")
        private val colorParameters = setOf(Parameter.TEMPERATURE, Parameter.TINT, Parameter.SATURATION,
            Parameter.CONTRAST, Parameter.HIGHLIGHTS, Parameter.SHADOWS)
        private val keepPrefix = Regex("^(?:保持|保留|不要改变|不要调整|不要调节|不要改|不要调|不要动|别调整|别调节|别改|别调|别动|不改|不调|不动)(?:现在的|当前的|当前|原有的|原来的)?")
        private val keepSuffix = Regex("(?:保持不变|不要改|不要调|不要动|别动|别改|不变|不动)$")
        private val zoomLabel = Regex("$unitNumber(?:×|x|倍)", RegexOption.IGNORE_CASE)
        private val other = setOf("其他不变", "其他不动", "其他保持不变", "其他别动", "别的别动", "其余不变")

        fun parse(input: String): CameraAdjustmentCommand? {
            val text = Normalizer.normalize(input, Normalizer.Form.NFKC)
                .replace(spaces, "").replace('−', '-').replace('⁄', '/').trimEnd('。', '.', '!')
            if (text.isEmpty() || '?' in text) return null
            val changes = mutableMapOf<Parameter, Change>()
            val preserve = mutableSetOf<Parameter>()
            var automatic = false
            var keepOthers = false
            for (part in text.split(clauses)) {
                val phrase = part.replaceFirst(prefix, "")
                when {
                    phrase in adjustment -> {
                        if (automatic) return null
                        automatic = true
                    }
                    phrase in other -> keepOthers = true
                    else -> {
                        val fixed = preservedParameters(phrase)
                        if (fixed != null) preserve.addAll(fixed) else {
                            val change = parseChange(phrase) ?: return null
                            val slight = change.direction != 0 && ('点' in part || '些' in part ||
                                "稍微" in part || "稍稍" in part)
                            if (changes.put(change.parameter, change.copy(slight = slight)) != null) return null
                        }
                    }
                }
            }
            if (automatic) {
                if (changes.isNotEmpty() || keepOthers) return null
                for (key in Parameter.entries) if (key !in preserve) changes[key] = Change(key)
            }
            if (changes.isEmpty() || changes.keys.any { it in preserve }) return null
            return CameraAdjustmentCommand(changes)
        }

        private fun preservedParameters(phrase: String): Set<Parameter>? {
            val label = phrase.replaceFirst(keepPrefix, "").replace(keepSuffix, "")
            if (label == phrase) return null
            return when {
                label in setOf("构图", "变焦", "焦距", "镜头", "倍率") || zoomLabel.matches(label) -> setOf(Parameter.ZOOM)
                label in setOf("曝光", "曝光补偿", "亮度") -> setOf(Parameter.EXPOSURE)
                label in setOf("颜色", "色彩", "调色", "色调") -> colorParameters
                label == "色温" -> setOf(Parameter.TEMPERATURE)
                else -> levels[label]?.let { setOf(it) }
            }
        }

        private fun parseChange(phrase: String): Change? {
            (light.matchEntire(phrase) ?: lightFirst.matchEntire(phrase))?.let {
                return Change(Parameter.EXPOSURE, if (it.groupValues[1] == "亮") 1 else -1)
            }
            (temperature.matchEntire(phrase) ?: temperatureFirst.matchEntire(phrase))?.let {
                return Change(Parameter.TEMPERATURE, if (it.groupValues[1] == "暖") 1 else -1)
            }
            zoomDirection.matchEntire(phrase)?.let {
                return Change(Parameter.ZOOM, if (it.groupValues[1] in setOf("拉近", "放大")) 1 else -1)
            }
            zoom.matchEntire(phrase)?.let {
                return number(it.groupValues[1])?.takeIf { value -> value > 0 }?.let { value -> Change(Parameter.ZOOM, amount = value) }
            }
            ev.matchEntire(phrase)?.let {
                return number(it.groupValues[1])?.let { value -> Change(Parameter.EXPOSURE, amount = value) }
            }
            evRelative.matchEntire(phrase)?.let {
                val value = number(it.groupValues[2]) ?: return null
                val delta = if (it.groupValues[1] in exposureIncrease) value else -value
                return Change(Parameter.EXPOSURE, amount = delta, relative = true)
            }
            val level = phrase.replace(degreeSuffix, "")
            for ((name, parameter) in levels) {
                val verb = when {
                    level.startsWith(name) -> level.removePrefix(name)
                    level.endsWith(name) -> level.removeSuffix(name)
                    else -> continue
                }
                val direction = verb.removePrefix("稍微").removePrefix("再").replace(degreeSuffix, "")
                if (direction in increase) return Change(parameter, 1)
                if (direction in decrease) return Change(parameter, -1)
            }
            return null
        }

        private fun number(text: String): Double? {
            val magnitude = text.removePrefix("-").removePrefix("+")
            val unsigned = spokenNumbers[magnitude] ?: if ('/' in magnitude) {
                val top = magnitude.substringBefore('/').toDoubleOrNull() ?: return null
                val bottom = magnitude.substringAfter('/').toDoubleOrNull()?.takeIf { it > 0 } ?: return null
                top / bottom
            } else magnitude.toDoubleOrNull() ?: return null
            return (if (text.startsWith('-')) -unsigned else unsigned).takeIf { it.isFinite() }
        }
    }
}
