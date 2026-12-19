import android.graphics.Rect
import com.xiaoti.auto.automation.ProductionCheck
import com.xiaoti.auto.ocr.OcrEngine.Line
import com.xiaoti.auto.rules.*

fun main() {
    fun line(s: String, y: Float, x: Float = 0.12f) = Line(s, Rect(), x, y)
    val scope = "灵眼3/7弹道计算狙击镜"
    val ammo = "7.62x51mm M62"
    val names = listOf("技术中心", "工作台", "制药台", "防具台")
    val rules = listOf("tech", "workbench", "pharmacy", "armor").map {
        ScreenRule(it, bindStation = it, bindRole = "craft_slot", screenText = listOf("全部类型"),
            targetText = if (it == "tech") scope else ammo, scrollToFind = true)
    }
    fun hits(lines: List<Line>) = Matcher.hits(rules, lines, 0.7f)
    val bar = listOf(line("价格", .12f), line("已解锁", .19f), line("品质 |全部型", .12f))
    val optics = listOf(line("技术中心", .05f), line("瞄具", .16f), line("价格", .16f))
    check(StationPage.read(optics, "瞄具").accepts("tech"))
    check(!StationPage.read(optics).hasList)
    check(!StationPage.read(optics, "头盔").hasList)
    check(StationPage.read(optics.dropLast(1), "瞄具").accepts("tech"))
    check(!StationPage.read(optics + line("工作台", .06f), "瞄具").accepts("tech"))
    check(!StationPage.read(optics.drop(1), "瞄具").accepts("tech"))
    check(StationPage.classify(listOf("防具台"), listOf("头盔", "品质"), "头盔").accepts("armor"))
    val tech = listOf(line("人技术中心", .05f), line(scope, .29f)) + bar
    check(hits(tech).single().target?.text == scope)
    check(hits(tech + line(ammo, .39f)).single().rule.id == "tech")
    check(hits(bar + line(ammo, .3f)).isEmpty())
    check(hits(tech + line("工作台", .06f)).isEmpty())
    check(hits(bar + line("工作台", .45f)).isEmpty())
    check(hits(bar + line("工作台", .08f, .72f)).isEmpty())
    check(hits(listOf(line("工作台", .06f), line("生产", .8f))).isEmpty())
    check(hits(listOf(line("全部类型", .12f))).isEmpty())
    for ((i, name) in names.withIndex()) {
        val head = listOf(line("<$name", .05f))
        check(hits(head + line("全部类型", .12f)).single().rule.id == rules[i].id)
        check(hits(head + bar).single().rule.id == rules[i].id)
        check(hits(head + bar.take(2)).single().rule.id == rules[i].id)
    }
    val work = listOf(line("工作台", .05f), line(ammo, .35f)) + bar
    check(hits(work).single().target?.text == ammo)
    val filtered = rules[1].copy(screenText = listOf(ammo))
    check(!Matcher.score(filtered, tech + line(ammo, .35f), .7f).matched)
    check(Matcher.score(filtered, work, .7f).target?.text == ammo)
    val old = StationPage.read(tech)
    val next = StationPage.read(work)
    val unknown = StationPage.read(emptyList())
    check(old.route("workbench", false, false) == StationPage.Route.WAIT_FOR_OVERVIEW)
    check(old.route("workbench", true, true) == StationPage.Route.WAIT_FOR_OVERVIEW)
    check(next.route("workbench", true, false) == StationPage.Route.WAIT_FOR_OVERVIEW)
    check(unknown.route("workbench", true, false) == StationPage.Route.WAIT_FOR_OVERVIEW)
    check(unknown.route("workbench", true, true) == StationPage.Route.RESTART)
    check(next.route("workbench", false, false) == StationPage.Route.CONTINUE)
    // 12:49 先见人H作台，生产后变成 <H作台。模拟同一轮选品、返回和总览确认。
    val misreadWork = listOf(line("人H作台", .05f), line("己解锁", .19f), line(ammo, .35f),
        line("|价格", .12f), line("品质", .12f), line("+|全部类型", .12f))
    check(hits(misreadWork).single().rule.id == "workbench")
    check(hits(misreadWork).single().target?.text == ammo)
    val afterTap = StationPage.read(listOf(line("<H作台", .05f), line("价格", .12f),
        line("品质", .12f), line(":|全部类型", .12f), line("剩余时间: 07:59:49", .8f, .7f)))
    check(afterTap.accepts("workbench"))
    val pending = ProductionCheck("workbench")
    check(!pending.takeBackAction(old.station, false))
    check(pending.takeBackAction(afterTap.station, false))
    check(!pending.takeBackAction(afterTap.station, false))
    check(pending.observe("workbench", "07:59:47", 500) == null)
    check(pending.observe("workbench", "07:59:46", 1300) == 28786L)
    for (title in listOf("<甜药台", "<世药台")) {
        val pharmacy = listOf(line(title, .05f), line("精密护甲维修包", .6f)) + bar
        check(hits(pharmacy).single().rule.id == "pharmacy")
        check(StationPage.read(pharmacy).route("workbench", false, false) == StationPage.Route.WAIT_FOR_OVERVIEW)
        check(hits(pharmacy + line("人H作台", .04f)).isEmpty())
    }
    check(hits(misreadWork + line("技术中心", .05f)).isEmpty())
    check(hits(bar + line("作台", .05f)).isEmpty())
    check(hits(bar + line("H作台", .4f)).isEmpty())
    check(hits(listOf(line("人H作台", .05f), line(ammo, .35f))).isEmpty())
    check(hits(listOf(line("价格", .12f), line("己解锁", .18f), line("防具台", .04f))).single().rule.id == "armor")
    println("StationPageTest passed")
}
