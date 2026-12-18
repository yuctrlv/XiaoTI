import com.xiaoti.auto.settings.AppSettings;
import com.xiaoti.auto.account.*;
import java.util.List;

public class TimeoutRotationTest {
    static void check(boolean value) { if (!value) throw new AssertionError(); }
    public static void main(String[] args) {
        AppSettings settings = AppSettings.INSTANCE;
        check(new AppSettings.Snapshot().getFrameTimeout() == 15);
        check(settings.resolveFrameTimeout(45) == 15);
        for (int n : new int[]{0, 15, 30, 90, 180}) check(settings.resolveFrameTimeout(n) == n);
        AccountProfile a = new AccountProfile("a",LoginPlatform.QQ,"1","","",true,0,"",0,0);
        AccountProfile b = new AccountProfile("b",LoginPlatform.QQ,"2","","",true,1,"",0,0);
        MultiAccountConfig cfg = new MultiAccountConfig(true,"a",List.of(a,b));
        check(cfg.viewedAccount("b").equals(b));
        check(cfg.getActiveAccountId().equals("a"));
        check(cfg.getRotationAccounts().equals(List.of(a,b)));
        check(new MultiAccountConfig(false,"a",List.of(a,b)).getRotationAccounts().isEmpty());
        check(new MultiAccountConfig(true,"a",List.of(b)).getRotationAccounts().isEmpty());
        System.out.println("Timeout and rotation checks passed");
    }
}
