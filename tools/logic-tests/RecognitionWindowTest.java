import com.xiaoti.auto.automation.RecognitionWindow;
import com.xiaoti.auto.account.AccountProfilePolicy;
import java.util.List;

public class RecognitionWindowTest {
    static int count;
    static void check(boolean ok) {
        if (!ok) throw new AssertionError("case " + (count + 1));
        count++;
    }
    public static void main(String[] args) {
        RecognitionWindow window = new RecognitionWindow();
        window.begin("armor", 1000);
        check(!window.claimSearch(true,false));
        window.begin("armor", 1543);
        check(window.claimSearch(true,true));
        check(!window.claimSearch(true,true));
        check(window.remaining(15999,0,45)==1);
        check(window.remaining(16000,0,45)==0);
        check(window.remaining(6000,5,15)==0);
        check(window.remaining(16000,60,0)==0);
        window.begin("pharmacy",16000);
        check(window.claimSearch(true,true));
        window.observeLoading(true);
        window.begin("pharmacy",32000);
        window.observeLoading(true);
        check(window.remaining(75999,0,15)==1);
        check(window.remaining(76000,0,15)==0);
        window.reset();
        window.begin("pharmacy",76000);
        check(window.remaining(76000,0,15)==15000);
        check(window.claimSearch(true,true));
        AccountProfilePolicy policy = AccountProfilePolicy.INSTANCE;
        check(!policy.dueForInspection(List.of(),1000));
        check(policy.dueForInspection(List.of(0L,0L),1000));
        check(!policy.dueForInspection(List.of(1200L,0L),1000));
        check(policy.dueForInspection(List.of(1000L,1200L),1000));
        check(policy.dueForInspection(List.of(950L),1000));
        System.out.println("Passed " + count);
    }
}
