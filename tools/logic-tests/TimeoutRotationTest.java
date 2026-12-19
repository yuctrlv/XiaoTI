import com.xiaoti.auto.settings.AppSettings;
import com.xiaoti.auto.account.*;
import java.util.List;
import kotlin.Pair;

public class TimeoutRotationTest {
    static void check(boolean value) { if (!value) throw new AssertionError(); }
    public static void main(String[] args) {
        AppSettings settings = AppSettings.INSTANCE;
        check(new AppSettings.Snapshot().getFrameTimeout() == 15);
        check(settings.resolveFrameTimeout(45) == 15);
        for (int n : new int[]{0, 30, 90, 180}) check(settings.resolveFrameTimeout(n) == 15);
        for (int n : new int[]{5, 10, 15}) check(settings.resolveFrameTimeout(n) == n);
        AccountProfile a = new AccountProfile("a",LoginPlatform.QQ,"1","","",true,0,"",0,0);
        AccountProfile b = new AccountProfile("b",LoginPlatform.QQ,"2","","",true,1,"",0,0);
        MultiAccountConfig cfg = new MultiAccountConfig(true,"a",List.of(a,b));
        check(cfg.viewedAccount("b").equals(b));
        check(cfg.getActiveAccountId().equals("a"));
        check(cfg.getRotationAccounts().equals(List.of(a,b)));
        check(new MultiAccountConfig(false,"a",List.of(a,b)).getRotationAccounts().isEmpty());
        AccountProfile disabled = new AccountProfile("a",LoginPlatform.QQ,"1","","",false,0,"",0,0);
        MultiAccountConfig single = new MultiAccountConfig(true,"a",List.of(disabled,b));
        check(single.getRotationAccounts().equals(List.of(b)));
        check(single.viewedAccount("a").equals(b));
        check(!single.getMissingTarget());
        check(single.getLoginTargets().equals(List.of(disabled,b)));
        check(new MultiAccountConfig(false,"a",List.of(b,a)).getLoginTargets().equals(List.of(a,b)));
        check(single.findById("a").equals(disabled));
        check(single.getRotationAccounts().equals(List.of(b)));
        check(new MultiAccountConfig(true,"a",List.of(b)).getRotationAccounts().equals(List.of(b)));
        check(new MultiAccountConfig(true,"a",List.of(disabled)).getMissingTarget());
        check(!new MultiAccountConfig(false,"a",List.of()).getMissingTarget());
        // 关闭自动轮换时，首页仍可预览全部已导入账号并仅在点击运行时切到所选账号
        MultiAccountConfig manualCfg = new MultiAccountConfig(false, "a", List.of(a, b));
        check(manualCfg.getPreviewAccounts().equals(List.of(a, b)));
        check(manualCfg.previewAccount("b").equals(b));
        check(manualCfg.resolveExecutionTargets("b").equals(List.of(b)));
        check(cfg.resolveExecutionTargets("b").equals(List.of(a, b)));
        check(new MultiAccountConfig(false, "", List.of()).resolveExecutionTargets("").isEmpty());
        AccountProfilePolicy policy = AccountProfilePolicy.INSTANCE;
        WakePolicy any = WakePolicy.ANY_STATION_READY;
        WakePolicy per = WakePolicy.PER_ACCOUNT_ALL_READY;
        WakePolicy all = WakePolicy.ALL_ACCOUNTS_READY;
        List<Long> first = List.of(0L, 100L, 400L);
        List<Long> second = List.of(200L, 300L);
        List<List<Long>> groups = List.of(first, second, List.of());
        var timed = List.of(new Pair<>(a, first), new Pair<>(b, second));
        check(policy.nextAlarmMsByPolicy(groups, 100L, any) == 120200L);
        check(policy.nextAlarmMsByPolicy(groups, 100L, per) == 120300L);
        check(policy.nextAlarmMsByPolicy(groups, 100L, all) == 120400L);
        check(policy.selectDueAccounts(timed, 100L, any).equals(List.of(a)));
        check(policy.selectDueAccounts(timed, 100L, per).isEmpty());
        check(policy.selectDueAccounts(timed, 300L, per).equals(List.of(b)));
        check(policy.selectDueAccounts(timed, 300L, all).isEmpty());
        check(policy.nextAlarmMsByPolicy(groups, 300L, per) == 120400L);
        var unknown = List.of(new Pair<>(a, List.of(0L)), new Pair<>(b, List.<Long>of()));
        for (WakePolicy mode : List.of(any, per, all)) {
            check(policy.selectDueAccounts(timed, 400L, mode).equals(List.of(a, b)));
            check(policy.selectDueAccounts(unknown, 100L, mode).equals(List.of(a)));
            check(policy.selectDueAccounts(List.of(), 100L, mode).isEmpty());
            check(policy.nextAlarmMsByPolicy(groups, 400L, mode) == 0L);
            check(policy.nextAlarmMsByPolicy(List.of(List.of(0L)), 100L, mode) == 0L);
        }
        System.out.println("Timeout and rotation checks passed");
    }
}
