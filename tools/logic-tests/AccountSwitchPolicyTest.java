import com.xiaoti.auto.account.AccountProfile;
import com.xiaoti.auto.account.MultiAccountConfig;
import com.xiaoti.auto.account.AccountProfilePolicy;
import com.xiaoti.auto.account.AccountSwitchPolicy;
import com.xiaoti.auto.account.AccountSwitchPolicy.AccountScreen;
import com.xiaoti.auto.account.AccountSwitchPolicy.NormPoint;
import com.xiaoti.auto.account.AccountSwitchPolicy.NormRect;
import com.xiaoti.auto.account.AccountSwitchPolicy.OcrBox;
import com.xiaoti.auto.account.AccountSwitchPolicy.QqAccountEntry;
import com.xiaoti.auto.account.AccountSwitchPolicy.ScreenDetection;
import com.xiaoti.auto.account.BindUidResult;
import com.xiaoti.auto.account.LoginPlatform;
import com.xiaoti.auto.account.UidVerifyOutcome;
import com.xiaoti.auto.automation.RecognitionWindow;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * 纯 JVM 逻辑单元测试（零 Android 依赖）：验证多号轮换识图规则与安全护栏。
 * 注意：全部测试数据均为脱敏构造数据，不含任何真实账号信息。
 */
public class AccountSwitchPolicyTest {
    private static int passed = 0;

    private static void check(String name, boolean cond) {
        if (!cond) {
            throw new AssertionError("FAILED: " + name);
        }
        passed++;
        System.out.println("PASS: " + name);
    }

    private static OcrBox box(String text, float l, float t, float r, float b) {
        return new OcrBox(text, l, t, r, b);
    }

    public static void main(String[] args) {
        AccountSwitchPolicy P = AccountSwitchPolicy.INSTANCE;
        RecognitionWindow clock = new RecognitionWindow();
        ScreenDetection auth = new ScreenDetection(AccountScreen.QQ_SECONDARY_AUTH, Map.of(), "");
        ScreenDetection unknown = new ScreenDetection(AccountScreen.UNKNOWN, Map.of(), "");
        ScreenDetection popup = new ScreenDetection(AccountScreen.UNKNOWN,
            Map.of(AccountSwitchPolicy.KEY_CLOSE_EVENT, new NormPoint(.95f, .067f)), "");
        clock.begin(auth.pageLabel(false, false), 0);
        check("dark transition keeps previous clock", unknown.pageLabel(false, false) == null);
        clock.begin(unknown.pageLabel(true, false), 14900);
        clock.begin(popup.pageLabel(false, false), 15200);
        check("ad has its own clock after QQ approval", clock.remaining(15200, 0, 15) == 14700);
        clock.begin(unknown.pageLabel(true, false), 28700);
        check("same ad cannot extend its timeout", clock.remaining(29900, 0, 15) == 0);
        OcrBox overview = box("特勤处",.01f,.02f,.13f,.09f);
        OcrBox tech = box("技术中心",.1f,.3f,.2f,.4f);
        OcrBox armor = box("防具台",.3f,.6f,.44f,.7f);
        OcrBox upgrade = box("升级制造",.01f,.14f,.12f,.20f);
        check("confirmed overview has return target", P.classifyScreen(Arrays.asList(overview, tech, armor, upgrade))
                .target(AccountSwitchPolicy.KEY_BACK_TO_LOBBY) != null);
        check("isolated header never produces a tap", P.classifyScreen(List.of(overview))
                .target(AccountSwitchPolicy.KEY_BACK_TO_LOBBY) == null);
        check("confirm dialog blocks navigation", P.classifyScreen(Arrays.asList(overview, tech, armor, upgrade,
                box("确认",.4f,.5f,.5f,.6f))).target(AccountSwitchPolicy.KEY_BACK_TO_LOBBY) == null);
        OcrBox play = box("前往游玩ト", .02f, .84f, .2f, .94f);
        OcrBox hazard = box("烽火地带", .01f,.1f,.2f,.2f);
        ScreenDetection mode = P.classifyScreen(List.of(hazard, play));
        check("hazard needs no other mode name", mode.target(AccountSwitchPolicy.KEY_ENTER_HAZARD) != null);
        check("another mode cannot trigger entry", P.classifyScreen(List.of(
            box("全面战场", .01f,.1f,.2f,.2f), play)).target(AccountSwitchPolicy.KEY_ENTER_HAZARD) == null);
        check("ignore play outside hazard column", P.classifyScreen(List.of(hazard,
            box("前往游玩", .42f,.84f,.6f,.94f))).target(AccountSwitchPolicy.KEY_ENTER_HAZARD) == null);
        check("dialog blocks mode entry", P.classifyScreen(List.of(hazard, play,
            box("确认",.4f,.5f,.5f,.6f))).target(AccountSwitchPolicy.KEY_ENTER_HAZARD) == null);
        clock.begin(mode.pageLabel(false, false), 30000);
        check("mode chooser starts next step", clock.remaining(30000, 0, 15) == 15000);
        check("isolated play text is not enough", P.classifyScreen(Arrays.asList(play))
            .target(AccountSwitchPolicy.KEY_ENTER_HAZARD) == null);

        // ── 1. 游戏登录页识别（含协议长句中的「同意」不误判为授权按钮） ──
        List<OcrBox> loginBoxes = Arrays.asList(
            box("微信登录", 0.35f, 0.75f, 0.49f, 0.82f),
            box("QQ登录", 0.51f, 0.75f, 0.65f, 0.82f),
            box("我已详细阅读并同意腾讯游戏许可及服务协议", 0.32f, 0.84f, 0.70f, 0.87f)
        );
        ScreenDetection loginDet = P.classifyScreen(loginBoxes);
        check("login page classified accurately",
            loginDet.getScreen() == AccountScreen.LOGIN_PAGE);
        check("login page finds QQ login & agreement checkbox target",
            loginDet.target(AccountSwitchPolicy.KEY_QQ_LOGIN) != null
                && loginDet.target(AccountSwitchPolicy.KEY_AGREEMENT_CHECKBOX) != null);
        NormRect cbRect = P.computeAgreementCheckboxRect(loginBoxes);
        check("agreement checkbox lies to the left of agreement text",
            cbRect != null && cbRect.getRight() < 0.32f && cbRect.getLeft() > 0.25f);
        check("checkbox brightness threshold distinguishes unchecked vs checked",
            !P.isCheckboxCheckedByBrightness(0.01f) && P.isCheckboxCheckedByBrightness(0.12f));

        // ── 2. QQ 授权确认首页（新机型悬浮小窗） ──
        List<OcrBox> authBoxes = Arrays.asList(
            box("三角洲行动 申请使用", 0.41f, 0.41f, 0.52f, 0.44f),
            box("你的QQ头像、昵称和朋友关系", 0.41f, 0.45f, 0.56f, 0.48f),
            box("同意", 0.48f, 0.69f, 0.52f, 0.73f),
            box("切换账号", 0.48f, 0.75f, 0.52f, 0.78f),
            // 背景透出的登录页文字，不能干扰授权页识别
            box("微信登录", 0.35f, 0.75f, 0.40f, 0.82f)
        );
        ScreenDetection authDet = P.classifyScreen(authBoxes);
        check("QQ auth confirm page prioritized over background login text",
            authDet.getScreen() == AccountScreen.QQ_AUTH_CONFIRM
                && authDet.target(AccountSwitchPolicy.KEY_AGREE) != null
                && authDet.target(AccountSwitchPolicy.KEY_SWITCH_ACCOUNT) != null);

        // 真机 ML Kit 噪声：按钮左侧带边框竖线「|同意」+ 繁体「切換账号」
        List<OcrBox> noisyAuth = Arrays.asList(
            box("三角洲行动申请使用", 0.41f, 0.41f, 0.52f, 0.44f),
            box("|同意", 0.48f, 0.69f, 0.52f, 0.73f),
            box("切換账号", 0.48f, 0.75f, 0.52f, 0.78f)
        );
        ScreenDetection noisyAuthDet = P.classifyScreen(noisyAuth);
        check("noisy ML Kit OCR ('|同意' & '切換账号') still classifies QQ auth confirm",
            noisyAuthDet.getScreen() == AccountScreen.QQ_AUTH_CONFIRM
                && noisyAuthDet.target(AccountSwitchPolicy.KEY_AGREE) != null
                && noisyAuthDet.target(AccountSwitchPolicy.KEY_SWITCH_ACCOUNT) != null);

        // ── 3. QQ 账号选择列表页（覆盖在授权页下半部） ──
        List<OcrBox> pickerFloating = Arrays.asList(
            box("三角洲行动 申请使用", 0.41f, 0.41f, 0.52f, 0.44f),
            box("选择要登录的账号", 0.40f, 0.53f, 0.48f, 0.56f),
            box("添加账号", 0.55f, 0.53f, 0.60f, 0.56f)
        );
        ScreenDetection pickerDet = P.classifyScreen(pickerFloating);
        check("QQ account picker prioritized over auth confirm",
            pickerDet.getScreen() == AccountScreen.QQ_ACCOUNT_PICKER);
        NormRect floatCrop = P.computeAccountListCropRect(pickerFloating);
        check("floating window dynamic crop fits narrow modal width",
            floatCrop != null && floatCrop.getLeft() >= 0.35f && floatCrop.getRight() <= 0.65f);

        // ── 4. 老机型全屏铺开：动态锚点尺子自动变宽 ──
        List<OcrBox> pickerFullscreen = Arrays.asList(
            box("三角洲行动 申请使用", 0.10f, 0.20f, 0.40f, 0.25f),
            box("选择要登录的账号", 0.08f, 0.42f, 0.32f, 0.47f),
            box("添加账号", 0.78f, 0.42f, 0.92f, 0.47f)
        );
        NormRect fullCrop = P.computeAccountListCropRect(pickerFullscreen);
        check("old device fullscreen dynamic crop expands to full width",
            fullCrop != null && fullCrop.getLeft() <= 0.08f && fullCrop.getRight() >= 0.92f
                && fullCrop.getWidth() > floatCrop.getWidth() * 2.5f);

        // ── 5. QQ 账号列表解析 + 安全避开最右侧「×」按钮 ──
        List<OcrBox> listCropBoxes = Arrays.asList(
            box("甲", 0.44f, 0.59f, 0.46f, 0.61f),
            box("100010001", 0.44f, 0.615f, 0.50f, 0.635f),
            box("×", 0.58f, 0.60f, 0.59f, 0.62f),
            box("测试小号B", 0.44f, 0.66f, 0.51f, 0.68f),
            box("20002O002", 0.44f, 0.685f, 0.50f, 0.705f), // 故意混入字母 O 测试纠偏
            box("测试三号", 0.44f, 0.73f, 0.51f, 0.75f),
            box("300030003", 0.44f, 0.755f, 0.50f, 0.775f)
        );
        List<QqAccountEntry> entries = P.parseQqAccountEntries(listCropBoxes, floatCrop);
        check("parsed 3 QQ account entries with single-char nickname & O->0 fix",
            entries.size() == 3
                && "100010001".equals(entries.get(0).getQqNumber())
                && "甲".equals(entries.get(0).getNickname())
                && "200020002".equals(entries.get(1).getQqNumber())
                && "测试小号B".equals(entries.get(1).getNickname())
                && "300030003".equals(entries.get(2).getQqNumber()));
        float safeMaxX = floatCrop.getLeft() + floatCrop.getWidth() * 0.62f;
        for (QqAccountEntry e : entries) {
            check("tap point stays safely left of delete X button for " + e.getQqNumber(),
                e.getTapPoint().getNx() <= safeMaxX + 0.0001f);
        }
        check("findTargetQqAccount exact match works",
            P.findTargetQqAccount(entries, "200020002") != null);
        check("findTargetQqAccount unique last-6-digits fallback works",
            P.findTargetQqAccount(entries, "999030003") != null);

        // 后 6 位冲突时绝不误选
        List<QqAccountEntry> dupSuffix = Arrays.asList(
            new QqAccountEntry("111234567", "A", new NormPoint(0.45f, 0.6f), box("111234567", 0.44f, 0.6f, 0.5f, 0.62f)),
            new QqAccountEntry("222234567", "B", new NormPoint(0.45f, 0.7f), box("222234567", 0.44f, 0.7f, 0.5f, 0.72f))
        );
        check("findTargetQqAccount refuses ambiguous suffix match",
            P.findTargetQqAccount(dupSuffix, "999234567") == null);

        // ── 6. QQ 二次信息授权页 ──
        List<OcrBox> secondaryBoxes = Arrays.asList(
            box("QQ 申请使用", 0.42f, 0.28f, 0.50f, 0.31f),
            box("你在三角洲行动的以下信息", 0.41f, 0.32f, 0.56f, 0.35f),
            box("游戏账号信息", 0.41f, 0.41f, 0.48f, 0.44f),
            box("同意", 0.48f, 0.67f, 0.52f, 0.71f),
            box("拒绝", 0.48f, 0.73f, 0.52f, 0.77f)
        );
        ScreenDetection secDet = P.classifyScreen(secondaryBoxes);
        check("QQ secondary auth classified accurately",
            secDet.getScreen() == AccountScreen.QQ_SECONDARY_AUTH
                && secDet.target(AccountSwitchPolicy.KEY_AGREE) != null);

        // ── 7. 游戏大厅 + CN UID 解析（剥离实时时间戳） ──
        List<OcrBox> lobbyBoxes = Arrays.asList(
            box("特勤处", 0.33f, 0.90f, 0.38f, 0.94f),
            box("行前备战", 0.80f, 0.84f, 0.96f, 0.95f),
            box("设置", 0.96f, 0.06f, 0.99f, 0.09f)
        );
        ScreenDetection lobbyDet = P.classifyScreen(lobbyBoxes);
        check("game lobby classified with top-right settings target",
            lobbyDet.getScreen() == AccountScreen.GAME_LOBBY
                && lobbyDet.target(AccountSwitchPolicy.KEY_SETTINGS) != null);
        List<OcrBox> partialLobby = Arrays.asList(
            box("仓库", 0.02f, 0.90f, 0.05f, 0.95f),
            box("交易行", 0.16f, 0.90f, 0.23f, 0.95f), lobbyBoxes.get(1));
        check("missing blacksite can use two bottom anchors with deploy button",
            P.classifyScreen(partialLobby).getScreen() == AccountScreen.GAME_LOBBY);
        check("one bottom anchor is insufficient",
            P.classifyScreen(partialLobby.subList(1,3)).getScreen() != AccountScreen.GAME_LOBBY);
        check("CN UID strips trailing timestamp suffix",
            "123456789012345678901".equals(
                P.parseCnUid(Collections.singletonList("CN UID:123456789012345678901_202612161442"))));
        check("CN UID fallback works without CN prefix",
            "123456789012345678901".equals(
                P.parseCnUid(Collections.singletonList("123456789012345678901_202612161442"))));
        check("CN UID strips dot-separated timestamp from ML Kit OCR",
            "123456789012345678901".equals(
                P.parseCnUid(Collections.singletonList("CN UID:123456789012345678901.202612161431"))));

        // 真机实测 OCR 噪声：「QQ登录」被 ML Kit 认成「0日登录」，复选框被吞成前缀「<我已详细阅读...」
        List<OcrBox> noisyLogin = Arrays.asList(
            box("微信登录", 0.35f, 0.75f, 0.49f, 0.82f),
            box("0日登录", 0.51f, 0.75f, 0.65f, 0.82f),
            box("<我己洋细阅读井同意腾讯游戏许可及服务协议", 0.301f, 0.84f, 0.70f, 0.87f)
        );
        ScreenDetection noisyLoginDet = P.classifyScreen(noisyLogin);
        NormRect swallowedCb = P.computeAgreementCheckboxRect(noisyLogin);
        check("noisy ML Kit OCR ('0日登录' & '<我...') locates swallowed checkbox inside line.left",
            noisyLoginDet.getScreen() == AccountScreen.LOGIN_PAGE
                && noisyLoginDet.target(AccountSwitchPolicy.KEY_QQ_LOGIN) != null
                && swallowedCb != null
                && swallowedCb.getLeft() >= 0.30f && swallowedCb.getRight() <= 0.33f);

        // ── 8. 设置页 & 退出登录二次确认弹窗 ──
        List<OcrBox> settingsBoxes = Arrays.asList(
            box("模式切换", 0.02f, 0.12f, 0.12f, 0.16f),
            box("基础设置", 0.02f, 0.22f, 0.12f, 0.26f),
            box("退出登录", 0.88f, 0.90f, 0.98f, 0.95f)
        );
        ScreenDetection setDet = P.classifyScreen(settingsBoxes);
        check("game settings classified with logout target",
            setDet.getScreen() == AccountScreen.GAME_SETTINGS
                && setDet.target(AccountSwitchPolicy.KEY_LOGOUT) != null);

        List<OcrBox> logoutConfirmBoxes = Arrays.asList(
            box("模式切换", 0.02f, 0.12f, 0.12f, 0.16f),
            box("确定退出登录?", 0.45f, 0.40f, 0.55f, 0.44f),
            box("取消", 0.36f, 0.66f, 0.44f, 0.71f),
            box("确认", 0.56f, 0.66f, 0.64f, 0.71f)
        );
        ScreenDetection confirmDet = P.classifyScreen(logoutConfirmBoxes);
        check("logout confirm dialog prioritized over settings page",
            confirmDet.getScreen() == AccountScreen.LOGOUT_CONFIRM
                && confirmDet.target(AccountSwitchPolicy.KEY_CONFIRM) != null);

        String uid = "123456789012345678901";
        String typo = "123456789012345678902";
        check("truncated UID is rejected", P.parseCnUid(Collections.singletonList("CN UID:1234567890123")) == null);
        check("timestamp glued to UID is not an identifier",
            P.parseCnUid(Collections.singletonList("CN UID:" + uid + "202612161442")) == null);
        check("full labelled UID survives without timestamp", uid.equals(P.parseCnUid(Collections.singletonList("CN UID:" + uid))));
        check("labelled UID survives missing timestamp digit",
            uid.equals(P.parseCnUid(Collections.singletonList("CN UID:" + uid + " 20261218142"))));
        check("letters in UID itself are never repaired",
            P.parseCnUid(Collections.singletonList("CN UID:1234567890123456789O 202612181402")) == null);
        check("13 digits followed by OCR letter cannot be treated as complete",
            P.parseCnUid(Collections.singletonList("CN UID:1234567890123e5678901 202612181404")) == null);
        check("20 digit UID survives 11 digit suffix",
            "12345678901234567890".equals(P.parseCnUid(Collections.singletonList("CN UID:12345678901234567890 20261218140"))));
        check("settings verification requires exact full UID after selection",
            P.settingsDecision(uid, typo, true) == AccountSwitchPolicy.SettingsDecision.STOP &&
            P.settingsDecision(uid, uid, true) == AccountSwitchPolicy.SettingsDecision.RETURN_TO_LOBBY);
        check("initial other account can switch only before selection",
            P.settingsDecision(uid, typo, false) == AccountSwitchPolicy.SettingsDecision.SWITCH);
        check("first bind requires deliberate selection and valid reading",
            P.settingsDecision("", uid, false) == AccountSwitchPolicy.SettingsDecision.SWITCH &&
            P.settingsDecision("", uid, true) == AccountSwitchPolicy.SettingsDecision.RETURN_TO_LOBBY &&
            P.settingsDecision("", "123", true) == AccountSwitchPolicy.SettingsDecision.STOP);
        check("conflicting readings rejected", P.parseCnUid(Arrays.asList("UID:" + uid, "UID:" + typo)) == null);
        check("shorter label ignored when full UID available",
            uid.equals(P.parseCnUid(Arrays.asList("UID:1234567890123", uid + "_202612161442"))));
        AccountSwitchPolicy.UidSamples votes = new AccountSwitchPolicy.UidSamples();
        check("one bad observation never decides", votes.accept(1, typo) == null && votes.accept(2, uid) == null);
        check("cached frame does not confirm", votes.accept(2, uid) == null && votes.getAttempts() == 2);
        check("second fresh reading confirms", uid.equals(votes.accept(3, uid)));
        check("invalid observations reset confirmation", votes.accept(4, null) == null && votes.accept(5, uid) == null);
        check("two consistent different readings can be checked as a mismatch",
            votes.accept(6, typo) == null && typo.equals(votes.accept(7, typo)));

        // ── 9. 多号档案合并、CN UID 冲突拦截、核对与脱敏 ──
        AccountProfilePolicy M = AccountProfilePolicy.INSTANCE;
        AccountProfile oldAcc = new AccountProfile(
            "qq_100010001", LoginPlatform.QQ, "100010001", "大号备注",
            "11112222333344445555", true, 0, "[{\"id\":\"tech\"}]", 1000L, 5000L
        );
        List<AccountProfile> merged = M.mergeScannedAccounts(
            Collections.singletonList(oldAcc),
            entries,
            new HashSet<>(Arrays.asList("100010001", "200020002"))
        );
        check("mergeScannedAccounts preserves existing uid/stations/nickname and adds selected new account",
            merged.size() == 2
                && "大号备注".equals(merged.get(0).getNickname())
                && "11112222333344445555".equals(merged.get(0).getCnUid())
                && "[{\"id\":\"tech\"}]".equals(merged.get(0).getStationsJson())
                && "200020002".equals(merged.get(1).getQqNumber())
                && "测试小号B".equals(merged.get(1).getNickname()));

        check("cannot bind truncated UID",
            M.bindCnUid(merged, "qq_200020002", "1234567890123") instanceof BindUidResult.NotFound);
        check("correction changes only target UID",
            ((BindUidResult.Bound) M.bindCnUid(merged, merged.get(0).getId(), uid))
                .getUpdatedAccounts().get(1).equals(merged.get(1)));
        BindUidResult conflictRes = M.bindCnUid(merged, "qq_200020002", "11112222333344445555");
        check("bindCnUid blocks duplicate UID binding across different accounts",
            conflictRes instanceof BindUidResult.Conflict);

        BindUidResult okBind = M.bindCnUid(merged, "qq_200020002", "99998888777766665555");
        check("bindCnUid binds fresh UID cleanly",
            okBind instanceof BindUidResult.Bound
                && "99998888777766665555".equals(((BindUidResult.Bound) okBind).getBoundAccount().getCnUid()));

        AccountProfile unbound = merged.get(1);
        check("verifyLoggedInUid handles first-bind, matched, mismatch and unreadable",
            M.verifyLoggedInUid(unbound, "99998888777766665555") == UidVerifyOutcome.FIRST_BIND_NEEDED
                && M.verifyLoggedInUid(oldAcc, "11112222333344445555") == UidVerifyOutcome.MATCHED
                && M.verifyLoggedInUid(oldAcc, "99998888777766665555") == UidVerifyOutcome.MISMATCH
                && M.verifyLoggedInUid(oldAcc, "") == UidVerifyOutcome.UNREADABLE);

        AccountProfile disabledEarlier = new AccountProfile(
            "qq_300030003", LoginPlatform.QQ, "300030003", "停用号",
            "", false, 2, "", 0L, 2000L
        );
        AccountProfile enabledLater = new AccountProfile(
            "qq_200020002", LoginPlatform.QQ, "200020002", "启用二号",
            "", true, 1, "", 0L, 8000L
        );
        check("computeEarliestNextReadyMs ignores disabled accounts and picks earliest enabled",
            M.computeEarliestNextReadyMs(Arrays.asList(oldAcc, enabledLater, disabledEarlier)) == 5000L);

        List<AccountProfile> profiles = Arrays.asList(enabledLater, disabledEarlier, oldAcc);
        MultiAccountConfig cfg = new MultiAccountConfig(true, enabledLater.getId(), profiles);
        check("homepage lists only rotation targets in runner order",
            cfg.getRotationAccounts().equals(Arrays.asList(oldAcc, enabledLater)));
        check("homepage starts on active account",cfg.viewedAccount("") == enabledLater);
        check("browsing another account preserves login",
            cfg.viewedAccount(oldAcc.getId()) == oldAcc && cfg.getActiveAccountId().equals(enabledLater.getId()));
        check("disabled selection falls back to active account",
            cfg.viewedAccount(disabledEarlier.getId()) == enabledLater);
        check("missing active account falls back to first enabled",
            new MultiAccountConfig(true,"missing",profiles).viewedAccount("") == oldAcc);
        check("switch off shows single-account settings",
            new MultiAccountConfig(false,"",profiles).viewedAccount(oldAcc.getId()) == null);
        check("one enabled account still requires login verification",
            new MultiAccountConfig(true,"",Arrays.asList(oldAcc,disabledEarlier)).getRotationAccounts().equals(Collections.singletonList(oldAcc)));
        long now = 36_000_000L;
        check("overdue and unknown stations cannot hide the next future alarm",
            M.nextAlarmMs(Arrays.asList(0L, now - 300_000L, now + 1_800_000L, now + 900_000L), now)
                == now + 1_020_000L);
        check("no future station leaves scheduling to the fallback",
            M.nextAlarmMs(Arrays.asList(0L, now, now - 1), now) == 0L);
        check("time spent switching accounts does not shift the alarm",
            M.nextAlarmMs(Arrays.asList(now + 900_000L), now + 600_000L) == now + 1_020_000L);

        check("QQ masking remains separate from UID display",
            "100****01".equals(M.maskQqForLog("100010001")));

        // ── 10. 特勤处总览 & 制造列表返回大厅容错（实测 ML Kit 噪声：人特動处 / 升级級制造 / ぐ工作台）──
        List<OcrBox> noisyOverview = Arrays.asList(
            box("人特動处", 0.01f, 0.03f, 0.09f, 0.07f),
            box("升级級制造", 0.01f, 0.16f, 0.06f, 0.19f),
            box("技术中心", 0.12f, 0.20f, 0.19f, 0.24f),
            box("制药台", 0.12f, 0.60f, 0.19f, 0.64f),
            box("ぐ工作台", 0.28f, 0.20f, 0.35f, 0.24f),
            box("防具台", 0.28f, 0.60f, 0.35f, 0.64f),
            box("进入特動处", 0.80f, 0.89f, 0.96f, 0.95f)
        );
        ScreenDetection overviewDet = P.classifyScreen(noisyOverview);
        check("noisy blacksite overview ('人特動处' + '升级級制造') routes back to lobby",
            overviewDet.getScreen() == AccountScreen.UNKNOWN
                && overviewDet.target(AccountSwitchPolicy.KEY_BACK_TO_LOBBY) != null
                && "特勤处总览".equals(overviewDet.getDetail())
                && "特勤处总览".equals(overviewDet.pageLabel(false, false)));

        List<OcrBox> missingTitleOverview = Arrays.asList(
            box("技术中心", 0.12f, 0.20f, 0.19f, 0.24f),
            box("制药台", 0.12f, 0.60f, 0.19f, 0.64f),
            box("工作台", 0.28f, 0.20f, 0.35f, 0.24f),
            box("指挥中心", 0.45f, 0.32f, 0.52f, 0.36f)
        );
        ScreenDetection missingTitleDet = P.classifyScreen(missingTitleOverview);
        check("blacksite overview still routes back when top-left title is dropped by OCR",
            missingTitleDet.getScreen() == AccountScreen.UNKNOWN
                && missingTitleDet.target(AccountSwitchPolicy.KEY_BACK_TO_LOBBY) != null
                && "特勤处总览".equals(missingTitleDet.getDetail()));

        List<OcrBox> filteredStationList = Arrays.asList(
            box("ぐ工作台", 0.02f, 0.03f, 0.10f, 0.07f),
            box("瞄具", 0.03f, 0.13f, 0.08f, 0.17f),
            box("价格", 0.14f, 0.13f, 0.19f, 0.17f),
            box("品质", 0.22f, 0.13f, 0.27f, 0.17f),
            box("己解锁", 0.28f, 0.13f, 0.34f, 0.17f)
        );
        ScreenDetection stationListDet = P.classifyScreen(filteredStationList);
        check("filtered station list ('ぐ工作台' + '己解锁') routes back to overview",
            stationListDet.getScreen() == AccountScreen.UNKNOWN
                && stationListDet.target(AccountSwitchPolicy.KEY_BACK_TO_LOBBY) != null
                && "制造列表".equals(stationListDet.getDetail()));

        // ── 11. 手动点击「开始轮换」三层智能挑号：单号全造好下若有号已好部分台，直接跳过未到期号 ──
        List<kotlin.Pair<AccountProfile, List<Long>>> manualPairs = Arrays.asList(
            new kotlin.Pair<>(oldAcc, Arrays.asList(now + 10_000_000L, now + 20_000_000L)),
            new kotlin.Pair<>(enabledLater, Arrays.asList(now - 5_000L, now + 15_000_000L))
        );
        List<AccountProfile> manualPick = M.selectAccountsForManualRun(
            manualPairs, now, com.xiaoti.auto.account.WakePolicy.PER_ACCOUNT_ALL_READY
        );
        check("manual rotation skips fully-busy account and directly runs account with any ready station",
            manualPick.size() == 1 && manualPick.get(0).equals(enabledLater));

        // ── 12. 多号轮换「就近优先」排序（优先先跑首页选中或游戏内已登录账号，少切一次号）──
        List<AccountProfile> twoDue = Arrays.asList(oldAcc, enabledLater);
        check("prioritizeExecutionOrder puts viewed/active second account first",
            M.prioritizeExecutionOrder(twoDue, enabledLater.getId(), oldAcc.getId())
                .equals(Arrays.asList(enabledLater, oldAcc)));
        check("prioritizeExecutionOrder falls back to secondary preference when primary is not in due list",
            M.prioritizeExecutionOrder(twoDue, disabledEarlier.getId(), enabledLater.getId())
                .equals(Arrays.asList(enabledLater, oldAcc)));
        check("prioritizeExecutionOrder keeps original order when no preference matches",
            M.prioritizeExecutionOrder(twoDue, "", "unknown_id")
                .equals(twoDue));

        // ── 13. 登录页「登录超时 / 操作频繁 / 正在登录」瞬态提示检测与阶梯退避 ──
        check("detects login timeout toast on login page",
            P.isLoginTransientNotice(Arrays.asList("微信登录", "QQ登录", "登录超时，请稍后再试")));
        check("detects rate-limit and in-progress login toasts",
            P.isLoginTransientNotice(Arrays.asList("操作过于频繁"))
                && P.isLoginTransientNotice(Arrays.asList("正在登录中...")));
        check("normal login page text never false-triggers transient notice",
            !P.isLoginTransientNotice(Arrays.asList(
                "微信登录", "QQ登录", "已详细阅读并同意腾讯游戏许可及服务协议和隐私保护指引", "注销账号", "联系客服"
            )));
        check("login QQ retry cooldown uses 5s on transient notice and 4s->6s->8s backoff otherwise",
            P.loginQqRetryCooldownMs(1, true) == 5_000L
                && P.loginQqRetryCooldownMs(1, false) == 4_000L
                && P.loginQqRetryCooldownMs(2, false) == 6_000L
                && P.loginQqRetryCooldownMs(3, false) == 8_000L
                && P.loginQqRetryCooldownMs(5, false) == 8_000L);

        // ── 14. 虚拟副屏跨屏 QQ 授权接力门禁（HyperOS 兼容 + 绝不误点普通 QQ 聊天）──
        check("isQqAuthScreen matches only the 3 QQ OAuth screens",
            P.isQqAuthScreen(AccountScreen.QQ_AUTH_CONFIRM)
                && P.isQqAuthScreen(AccountScreen.QQ_ACCOUNT_PICKER)
                && P.isQqAuthScreen(AccountScreen.QQ_SECONDARY_AUTH)
                && !P.isQqAuthScreen(AccountScreen.LOGIN_PAGE)
                && !P.isQqAuthScreen(AccountScreen.GAME_LOBBY)
                && !P.isQqAuthScreen(AccountScreen.UNKNOWN));
        check("shouldProbeMainScreenForQqRelay triggers only on virtual display + unlocked + QQ foreground in window",
            P.shouldProbeMainScreenForQqRelay(false, false, 3_000L, "com.tencent.mobileqq", false)
                && P.shouldProbeMainScreenForQqRelay(false, true, 40_000L, "com.tencent.mobileqq", false));
        check("shouldProbeMainScreenForQqRelay blocks main-display mode, lockscreen, other apps, and stale window",
            !P.shouldProbeMainScreenForQqRelay(true, false, 2_000L, "com.tencent.mobileqq", false)
                && !P.shouldProbeMainScreenForQqRelay(false, false, 2_000L, "com.tencent.mobileqq", true)
                && !P.shouldProbeMainScreenForQqRelay(false, false, 2_000L, "com.tencent.tmgp.dfm", false)
                && !P.shouldProbeMainScreenForQqRelay(false, false, 20_000L, "com.tencent.mobileqq", false));

        System.out.println("\nALL " + passed + " ACCOUNT SWITCH POLICY TESTS PASSED.");
    }
}
