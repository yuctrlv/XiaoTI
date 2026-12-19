import com.xiaoti.auto.settings.AppSettings;
import com.xiaoti.auto.account.*;
import java.util.List;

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
        System.out.println("Timeout and rotation checks passed");
    }
}
