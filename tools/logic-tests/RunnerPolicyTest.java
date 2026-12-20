import com.xiaoti.auto.automation.RunnerPolicy;
import com.xiaoti.auto.automation.RunnerPolicy.AdvanceDecision;
import com.xiaoti.auto.automation.RunnerPolicy.LoopSpec;
import com.xiaoti.auto.automation.RunnerPolicy.PauseReason;
import com.xiaoti.auto.automation.RunnerPolicy.PostTapRepeatDecision;
import com.xiaoti.auto.automation.RunnerPolicy.RepeatKind;
import com.xiaoti.auto.automation.RunnerPolicy.ResumeAction;
import com.xiaoti.auto.automation.RunnerPolicy.RoiPixelRect;
import com.xiaoti.auto.automation.RunnerPolicy.SyncResult;
import kotlin.Pair;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 纯 JVM 逻辑单元测试（零 Android / 零 JUnit 依赖，直接针对编译后的 RunnerPolicy.class 运行）。
 *
 * 运行方式：
 *   javac -cp "app\build\tmp\kotlin-classes\debug;<kotlin-stdlib.jar>" tools\logic-tests\RunnerPolicyTest.java
 *   java  -cp "app\build\tmp\kotlin-classes\debug;<kotlin-stdlib.jar>;tools\logic-tests" RunnerPolicyTest
 */
public class RunnerPolicyTest {
    private static int passed = 0;

    private static void check(String name, boolean cond) {
        if (!cond) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
        System.out.println("PASS: " + name);
    }

    public static void main(String[] args) {
        RunnerPolicy P = RunnerPolicy.INSTANCE;

        com.xiaoti.auto.rules.Similarity matcher = com.xiaoti.auto.rules.Similarity.INSTANCE;
        String helmet = "DICH-1战术头盔";
        check("old fuzzy threshold reproduced the recorded false positive",
            matcher.best(helmet,"DICH-9重型头盔") >= .70f);
        check("first screen cannot select another model",
            Arrays.asList("GT5野战背包","H70夜视精英头盔","DICH-9重型头盔","GT5 指挥官买盔","泰坦防弹裝甲")
                .stream().noneMatch(line -> matcher.craftScore(helmet,line) >= .70f));
        check("do not accept incorrect title even with identical suffix",
            matcher.craftScore(helmet,"令DICH-9战术头盔") == 0f);
        check("DICH-11 cannot satisfy DICH-1",matcher.craftScore(helmet,"DICH-11战术头盔")==0f);
        check("missing model number is not a match",matcher.craftScore(helmet,"DICH战术头盔")==0f);
        check("model survives OCR spaces and dash",matcher.craftScore(helmet,"令DICH – 1 战术头盔")>=.72f);
        check("zero/O OCR tolerance",matcher.craftScore("H09防暴头盔","HO9防暴头盔")>=.72f);
        check("OE2 vs *0E2 OCR tolerance",matcher.craftScore("OE2战斗兴奋剂","*0E2战斗兴奋剂")>=.72f);
        check("actual ammo title",matcher.craftScore("7.62x51mm M62","令7.62x51mm M62*120")>=.72f);
        check("ammo title survives dropped M after mm",matcher.craftScore("7.62x51mm M62","令7.62x51mm 62*120")>=.72f);
        check("wrong ammo code",matcher.craftScore("7.62x51mm M62","7.62x51mm M61*120")==0f);
        check("actual scope title",matcher.craftScore("灵眼3/7弹道计算狙击镜","必灵眼3/7弹道计算狙击鏡")>=.72f);
        check("actual repair kit",matcher.craftScore("精密头盔维修包","今精密头盔维修包")>=.72f);

        check("frozen account blocks automatic confirmation", P.accountBlocked("你的账号 已被冻结"));
        check("observation period stops automation", P.accountBlocked("当前账号处于观察期"));
        check("unfreeze notice is not a penalty", !P.accountBlocked("账号已解除冻结"));
        check("normal announcement", !P.accountBlocked("活动期间请遵守游戏规则"));
        // ── 1. Timeout policy ──
        check("timeout=0 never times out even after 10 hours",
            !P.isTimedOut(0L, 36_000_000L, 0));
        check("timeout=45s not timed out at 44.9s",
            !P.isTimedOut(1000L, 45_900L, 45));
        check("timeout=45s times out at 45.0s",
            P.isTimedOut(1000L, 46_000L, 45));
        check("timeout clamped min 5s (passing 2 behaves as 5s)",
            !P.isTimedOut(0L, 4_999L, 2) && P.isTimedOut(0L, 5_000L, 2));

        // ── 2. Smart lookahead ──
        check("startup unlocated always looks ahead",
            P.shouldLookahead(false, 1, false, true));
        check("NOTIFY step with following steps looks ahead on tick 1",
            P.shouldLookahead(true, 1, true, true));
        check("TAP step looks ahead on tick 2, 4, not tick 1, 3",
            !P.shouldLookahead(true, 1, false, true)
                && P.shouldLookahead(true, 2, false, true)
                && !P.shouldLookahead(true, 3, false, true)
                && P.shouldLookahead(true, 4, false, true));
        check("last step (no following steps) does not look ahead once located",
            !P.shouldLookahead(true, 2, true, false));

        // ── 3. Lookahead candidate indices & loop boundary clamping ──
        List<String> steps = Arrays.asList("r1_lobby", "r2_station", "r3_bullet", "r4_craft", "r5_exit", "r6_done");
        Set<String> done = new HashSet<>(Collections.singletonList("r1_lobby"));
        List<Integer> candsForward = P.lookaheadCandidateIndices(1, steps, done, true, steps.size() - 1);
        check("located at index 1 only checks forward [2, 3, 4, 5]",
            candsForward.equals(Arrays.asList(2, 3, 4, 5)));
        List<Integer> candsClamped = P.lookaheadCandidateIndices(1, steps, done, true, 4);
        check("located inside loop [1..4] clamps lookahead to [2, 3, 4], never escaping to index 5",
            candsClamped.equals(Arrays.asList(2, 3, 4)));
        List<Integer> candsStartup = P.lookaheadCandidateIndices(0, steps, done, false, steps.size() - 1);
        check("unlocated skips done rules -> [1, 2, 3, 4, 5]",
            candsStartup.equals(Arrays.asList(1, 2, 3, 4, 5)));

        // ── 4. Progress sync ──
        SyncResult syncTapped = P.computeSyncJump(steps, "r3_bullet", true);
        check("sync jump to Step 3 (tapped) -> index=2, acted=true, done={r1,r2}",
            syncTapped != null
                && syncTapped.getNewIndex() == 2
                && syncTapped.getActed()
                && syncTapped.getDoneRuleIds().equals(new HashSet<>(Arrays.asList("r1_lobby", "r2_station"))));
        SyncResult syncRecOnly = P.computeSyncJump(steps, "r3_bullet", false);
        check("sync jump to Step 3 (recognize-only) -> index=2, acted=false",
            syncRecOnly != null && syncRecOnly.getNewIndex() == 2 && !syncRecOnly.getActed());
        check("sync jump to unknown rule returns null",
            P.computeSyncJump(steps, "non_existent", false) == null);

        // ── 5. Resume action disambiguation ──
        check("resume from NOTIFY_WAIT advances next step",
            P.resolveResumeAction(PauseReason.NOTIFY_WAIT) == ResumeAction.ADVANCE_NEXT_STEP);
        check("resume from TIMEOUT retries current step",
            P.resolveResumeAction(PauseReason.TIMEOUT) == ResumeAction.RETRY_CURRENT_STEP);
        check("resume from TAP_FAILED retries current step",
            P.resolveResumeAction(PauseReason.TAP_FAILED) == ResumeAction.RETRY_CURRENT_STEP);
        check("resume from MANUAL retries current step",
            P.resolveResumeAction(PauseReason.MANUAL) == ResumeAction.RETRY_CURRENT_STEP);

        // ── 6. ROI crop & full-frame center remapping ──
        RoiPixelRect roi = P.computeRoiRect(2048, 930, true, 0.5f, 0.5f, 0.9f, 0.9f);
        check("ROI applied cleanly inside 2048x930 landscape frame",
            roi.getApplied() && roi.getLeft() == 1024 && roi.getTop() == 465
                && roi.getWidth() == 819 && roi.getHeight() == 372);
        RoiPixelRect full = P.computeRoiRect(2048, 930, false, 0.5f, 0.5f, 0.9f, 0.9f);
        check("ROI disabled returns full frame with applied=false",
            !full.getApplied() && full.getLeft() == 0 && full.getWidth() == 2048 && full.getHeight() == 930);
        Pair<Float, Float> norm = P.remapCenterNorm(100, 50, 200, 150, roi.getLeft(), roi.getTop(), 2048, 930);
        check("ROI center remaps accurately to full-frame normalized coords",
            Math.abs(norm.getFirst() - (1174f / 2048f)) < 0.001f
                && Math.abs(norm.getSecond() - (565f / 930f)) < 0.001f);

        // ── 7. Stage 2: LoopBlock finite times=3 ──
        LoopSpec finiteLoop = new LoopSpec("lp1", "r2_station", "r5_exit", 3, "r_no_mat");
        List<LoopSpec> loops = Collections.singletonList(finiteLoop);
        check("findEnclosingLoop detects index 3 inside [1..4]",
            P.findEnclosingLoop(3, steps, loops) != null
                && P.findEnclosingLoop(3, steps, loops).getFirst().getId().equals("lp1"));
        check("findEnclosingLoop returns null outside loop (index 0 and 5)",
            P.findEnclosingLoop(0, steps, loops) == null
                && P.findEnclosingLoop(5, steps, loops) == null);

        Map<String, Integer> counts = new HashMap<>();
        // Round 1 end (index 4) -> loop back to index 1, count=1
        AdvanceDecision d1 = P.advanceStepIndex(4, steps, loops, counts);
        check("finite loop round 1 loops back to index 1 with count=1 and resets doneRules",
            d1.getLoopedBack()
                && d1.getNextIndex() == 1
                && d1.getCompletedRounds() == 1
                && d1.getResetDoneRuleIds().containsAll(Arrays.asList("r2_station", "r3_bullet", "r4_craft", "r5_exit")));
        // Round 2 end -> loop back to index 1, count=2
        AdvanceDecision d2 = P.advanceStepIndex(4, steps, loops, d1.getUpdatedLoopCounts());
        check("finite loop round 2 loops back to index 1 with count=2",
            d2.getLoopedBack() && d2.getNextIndex() == 1 && d2.getCompletedRounds() == 2);
        // Round 3 end -> exits loop to index 5 and clears count
        AdvanceDecision d3 = P.advanceStepIndex(4, steps, loops, d2.getUpdatedLoopCounts());
        check("finite loop round 3 exits to index 5 and clears loop counter",
            !d3.getLoopedBack() && d3.getNextIndex() == 5 && !d3.getUpdatedLoopCounts().containsKey("lp1"));

        // ── 8. Stage 2: Infinite loop times=0 ──
        LoopSpec infLoop = new LoopSpec("lp_inf", "r2_station", "r5_exit", 0, "r_no_mat");
        Map<String, Integer> infCounts = Collections.singletonMap("lp_inf", 99);
        AdvanceDecision dInf = P.advanceStepIndex(4, steps, Collections.singletonList(infLoop), infCounts);
        check("infinite loop times=0 still loops back after 100 rounds",
            dInf.getLoopedBack() && dInf.getNextIndex() == 1 && dInf.getCompletedRounds() == 100);

        // ── 9. Stage 2: Multi-template rotation (Bullet A -> B -> C -> A) ──
        check("selectRotatedTemplateIndex cycles 0->1->2->0 for 3 templates",
            P.selectRotatedTemplateIndex(3, 0) == 0
                && P.selectRotatedTemplateIndex(3, 1) == 1
                && P.selectRotatedTemplateIndex(3, 2) == 2
                && P.selectRotatedTemplateIndex(3, 3) == 0
                && P.selectRotatedTemplateIndex(3, -1) == 0
                && P.selectRotatedTemplateIndex(0, 5) == 0);

        // ── 10. Per-step re-recognize repeat policy ──
        check("TIMES(1) returns STANDARD_SINGLE",
            P.decideAfterRepeatTap(RepeatKind.TIMES, 1, 1) == PostTapRepeatDecision.STANDARD_SINGLE);
        check("TIMES(5) taps 1..4 return WAIT_AND_RE_RECOGNIZE, tap 5 returns ADVANCE_STEP_NOW",
            P.decideAfterRepeatTap(RepeatKind.TIMES, 5, 1) == PostTapRepeatDecision.WAIT_AND_RE_RECOGNIZE
                && P.decideAfterRepeatTap(RepeatKind.TIMES, 5, 4) == PostTapRepeatDecision.WAIT_AND_RE_RECOGNIZE
                && P.decideAfterRepeatTap(RepeatKind.TIMES, 5, 5) == PostTapRepeatDecision.ADVANCE_STEP_NOW);
        check("UNTIL_GONE always returns HOLD_UNTIL_DISAPPEAR",
            P.decideAfterRepeatTap(RepeatKind.UNTIL_GONE, 1, 1) == PostTapRepeatDecision.HOLD_UNTIL_DISAPPEAR
                && P.decideAfterRepeatTap(RepeatKind.UNTIL_GONE, 1, 15) == PostTapRepeatDecision.HOLD_UNTIL_DISAPPEAR);
        check("INFINITE always returns WAIT_AND_RE_RECOGNIZE even at tap 1000",
            P.decideAfterRepeatTap(RepeatKind.INFINITE, 1, 1) == PostTapRepeatDecision.WAIT_AND_RE_RECOGNIZE
                && P.decideAfterRepeatTap(RepeatKind.INFINITE, 1, 1000) == PostTapRepeatDecision.WAIT_AND_RE_RECOGNIZE);
        check("allowLookaheadDuringStep blocks lookahead during INFINITE and mid-repeat TIMES/UNTIL_GONE",
            !P.allowLookaheadDuringStep(RepeatKind.INFINITE, 1, 0, true, 2, false, true)
                && !P.allowLookaheadDuringStep(RepeatKind.TIMES, 5, 2, true, 2, false, true)
                && !P.allowLookaheadDuringStep(RepeatKind.UNTIL_GONE, 1, 1, true, 2, false, true)
                && P.allowLookaheadDuringStep(RepeatKind.TIMES, 5, 0, true, 2, false, true));

        // ── 11. v2.0 Scroll bottom detection, page cache plan, loop guard, humanize offset ──
        check("isScrollBottomReached triggers when frame diff <= 2.5%",
            P.isScrollBottomReached(0.0f, 2.5f)
                && P.isScrollBottomReached(2.5f, 2.5f)
                && !P.isScrollBottomReached(12.3f, 2.5f)
                && !P.isScrollBottomReached(-1f, 2.5f));
        check("planScrollPages prioritizes remembered page then scans remaining",
            P.planScrollPages(4, 5).equals(Arrays.asList(4, 1, 2, 3, 5))
                && P.planScrollPages(0, 3).equals(Arrays.asList(1, 2, 3)));
        check("shouldTriggerLoopGuard triggers on >= 5 hits inside 60s window",
            P.shouldTriggerLoopGuard(Arrays.asList(10_000L, 20_000L, 30_000L, 40_000L, 50_000L), 60_000L, 60_000L, 5)
                && !P.shouldTriggerLoopGuard(Arrays.asList(1_000L, 20_000L, 30_000L, 40_000L, 50_000L), 70_000L, 60_000L, 5));
        kotlin.Pair<Float, Float> hOff = P.humanizeOffset(0.5f, 0.5f, 0.01f, 1.0f, -1.0f);
        check("humanizeOffset stays clamped and shifts by radius",
            Math.abs(hOff.getFirst() - 0.51f) < 0.0001f && Math.abs(hOff.getSecond() - 0.49f) < 0.0001f);
        kotlin.Pair<Float, Float> hClamp = P.humanizeOffset(0.995f, 0.005f, 0.02f, 1.0f, -1.0f);
        check("humanizeOffset clamps to [0.01, 0.99]",
            hClamp.getFirst() <= 0.99f && hClamp.getSecond() >= 0.01f);

        kotlin.Pair<Float, Float> safeTap = P.computeSafeBoxTap(0.2f, 0.4f, 0.6f, 0.8f, 0.25f, 0.25f, 0.75f, 0.75f, 0.5f, 0.5f);
        check("computeSafeBoxTap maps center of safe sub-box accurately across resolutions",
            Math.abs(safeTap.getFirst() - 0.4f) < 0.001f && Math.abs(safeTap.getSecond() - 0.6f) < 0.001f);

        // ── 12. Stage isolation & foreground station/craft linkage ──
        List<RunnerPolicy.StageRuleMeta> metas = Arrays.asList(
            new RunnerPolicy.StageRuleMeta("r_enter", "进入特勤处", true, false, "", ""),
            new RunnerPolicy.StageRuleMeta("r_wb_col", "工作台-收菜", true, false, "workbench", "collect"),
            new RunnerPolicy.StageRuleMeta("r_wb_m62", "工作台-造M62", true, false, "workbench", "craft:M62"),
            new RunnerPolicy.StageRuleMeta("r_wb_rip", "工作台-造RIP", true, false, "workbench", "craft:RIP"),
            new RunnerPolicy.StageRuleMeta("r_arm_col", "防具台-收菜", true, false, "armor", "collect")
        );
        Set<String> enabledSt = Collections.singleton("workbench");
        Map<String, String> craftSel = Collections.singletonMap("workbench", "M62");
        List<RunnerPolicy.StageSlice> slices = P.buildExecutionStages(metas, enabledSt, craftSel);
        check("buildExecutionStages isolates groups, skips unchecked armor, and keeps only selected craft:M62",
            slices.size() == 3
                && "进入特勤处".equals(slices.get(0).getStageName())
                && "工作台-收菜".equals(slices.get(1).getStageName())
                && "工作台-造M62".equals(slices.get(2).getStageName()));
        List<RunnerPolicy.StageSlice> collectOnly = P.buildExecutionStages(metas, enabledSt, Collections.singletonMap("workbench", ""));
        check("buildExecutionStages skips all craft:* stages when station is collect-only",
            collectOnly.size() == 2);

        List<RunnerPolicy.StageRuleMeta> slotMetas = Arrays.asList(
            new RunnerPolicy.StageRuleMeta("s_col", "工作台", true, false, "workbench", "collect"),
            new RunnerPolicy.StageRuleMeta("s_slot", "工作台", true, false, "workbench", "craft_slot"),
            new RunnerPolicy.StageRuleMeta("s_after", "工作台", true, false, "workbench", "craft_after")
        );
        check("buildExecutionStages skips craft_slot and craft_after when station is collect-only",
            P.buildExecutionStages(slotMetas, enabledSt, Collections.singletonMap("workbench", "")).get(0).getRuleIds().size() == 1
                && P.buildExecutionStages(slotMetas, enabledSt, craftSel).get(0).getRuleIds().size() == 3);

        // ── 13. Countdown OCR parser ──
        check("parseCountdownSeconds parses HH:MM:SS, MM:SS, Chinese formats and rejects invalid",
            P.parseCountdownSeconds("剩余 03:42:15") == 13335L
                && P.parseCountdownSeconds("45:12") == 2712L
                && P.parseCountdownSeconds("2小时15分") == 8100L
                && P.parseCountdownSeconds("制造中") == -1L);
        check("parseCountdownSeconds strips leading clock-icon digit like 411:46:33 -> 11h46m33s",
            P.parseCountdownSeconds("411:46:33") == (11L * 3600L + 46L * 60L + 33L)
                && P.parseCountdownSeconds("904:24:40") == (4L * 3600L + 24L * 60L + 40L));
        check("parseCountdownSeconds recovers missing colon like 07:2027 and 0720:27 instead of truncating to MM:SS",
            P.parseCountdownSeconds("07:2027") == (7L * 3600L + 20L * 60L + 27L)
                && P.parseCountdownSeconds("0720:27") == (7L * 3600L + 20L * 60L + 27L));
        check("parseCountdownSeconds recovers both-colons-dropped 6-digit HHMMSS and dash-as-colon",
            P.parseCountdownSeconds(")112226 立な0") == (11L * 3600L + 22L * 60L + 26L)
                && P.parseCountdownSeconds("002921") == (29L * 60L + 21L)
                && P.parseCountdownSeconds(")06:39-54") == (6L * 3600L + 39L * 60L + 54L)
                && P.parseCountdownSeconds("CN UID:123456789012345678901") == -1L);

        // ── 14. Scroll bottom detection with OCR overlap guard ──
        float diffPageOverlap = P.ocrLineOverlapRatio(
            Arrays.asList("GT5野战背包", "H70夜视精英头盔", "DICH-9重型头盔", "全部类型", "52ms"),
            Arrays.asList("特里克MAS2.0装甲", "GTO重型战术包", "D7战术背包", "全部类型", "53ms")
        );
        check("ocrLineOverlapRatio detects new page items even when header stays same",
            diffPageOverlap >= 0f && diffPageOverlap < 0.5f);
        check("isScrollBottomReachedWithOcr does NOT false-stop on dark list with 1.0% pixel diff when OCR changed",
            !P.isScrollBottomReachedWithOcr(1.0f, diffPageOverlap, 2.5f, 0.85f));
        float samePageOverlap = P.ocrLineOverlapRatio(
            Arrays.asList("H09 防暴头盔", "GTO重型战术包", "D7战术背包", "全部类型"),
            Arrays.asList("H09 防暴头盔", "GTO重型战术包", "D7战术背包", "全部类型")
        );
        check("isScrollBottomReachedWithOcr stops when both OCR is identical and pixel diff is low",
            samePageOverlap >= 0.99f && P.isScrollBottomReachedWithOcr(0.8f, samePageOverlap, 2.5f, 0.85f));

        // ── 15. Game loading / resource check grace detection ──
        check("isGameLoadingText detects resource check, init and engine splash screens",
            P.isGameLoadingText("三角洲行动 / 正在检查扩展资源 / 25.0%")
                && P.isGameLoadingText("正在初始化…")
                && P.isGameLoadingText("TiMi / Unreal Engine"));
        check("isGameLoadingText returns false on login or lobby screens",
            !P.isGameLoadingText("QQ登录 / 微信登录 / 开始游戏")
                && !P.isGameLoadingText("特勤处 / 仓库 / 改枪台"));

        // ── 16. Dropdown category OCR tolerance & safe in-menu swipe bounds ──
        check("matchesCategoryLabel tolerates real ML Kit misreads ('喵具', '买盔', '搶口') without confusing grips",
            P.matchesCategoryLabel("瞄具", "喵具")
                && P.matchesCategoryLabel("瞄具", "光学瞄具")
                && P.matchesCategoryLabel("头盔", "买盔")
                && P.matchesCategoryLabel("枪口", "搶口")
                && !P.matchesCategoryLabel("前握把", "后握把")
                && !P.matchesCategoryLabel("后握把", "前握把"));
        float[] swipeDown = P.computeDropdownSwipe(
            Arrays.asList(0.19f, 0.26f, 0.33f, 0.40f, 0.60f),
            Arrays.asList(0.21f, 0.22f, 0.21f, 0.22f),
            0.225f,
            true
        );
        check("computeDropdownSwipe ignores underlying list y=0.60 and keeps swipe strictly inside dropdown",
            swipeDown[0] >= 0.185f && swipeDown[0] <= 0.275f
                && swipeDown[1] <= 0.44f && swipeDown[1] > swipeDown[2]
                && swipeDown[2] >= 0.175f);

        // ── 17. Market price-change modal detection across all 4 stations ──
        check("isPriceChangeDialog catches trade price change modal and ignores normal craft pages",
            P.isPriceChangeDialog("A价格变动提醒 / 低级燃料*3 / 初级子弹生产零件 / 部分数量的物品价格有变动,请确认是否购买")
                && P.isPriceChangeDialog("价格变动 / 来自:交易行 / 41,736")
                && !P.isPriceChangeDialog("<工作台 / 价格 / 品质 / 全部类型 / 7.62x51mm M62 / 生产"));
        check("extractAlreadyCraftingSeconds detects crafting station detail page and ignores idle page",
            P.extractAlreadyCraftingSeconds("<世药台 / OE2战斗兴奋剂 / &利余时间:11:22:18 / 中止") == (11L * 3600L + 22L * 60L + 18L)
                && P.extractAlreadyCraftingSeconds("<世药台 / OE2战斗兴奋剂 / &剩余时间: 1122:15 / 中止") == (11L * 3600L + 22L * 60L + 15L)
                && P.extractAlreadyCraftingSeconds("<世药台 / OE2战斗兴奋剂 / 08:00:00 / 生产") == -1L);

        System.out.println("ALL " + passed + " JVM LOGIC TESTS PASSED!");
    }
}
