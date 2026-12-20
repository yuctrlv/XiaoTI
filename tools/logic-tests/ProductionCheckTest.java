import com.xiaoti.auto.automation.ProductionCheck;

public final class ProductionCheckTest {
    private static int cases;
    private static void check(boolean pass) {
        if (!pass) throw new AssertionError("production case " + (cases + 1));
        cases++;
    }

    public static void main(String[] args) {
        ProductionCheck check = new ProductionCheck("workbench");
        check(!check.takeBackAction("tech", false));
        check(!check.takeBackAction(null, false));
        check(!check.takeBackAction("workbench", true));
        check(check.takeBackAction("workbench", false));
        check(!check.takeBackAction("workbench", false));
        check(check.observe("tech", "08:00:00", 900) == null);
        check(check.observe("workbench", "空闲中", 1000) == null);
        check(check.observe("workbench", "7.62x51mm M62", 1600) == null);
        check(check.observe("workbench", "07:58:44 11:59:49", 1800) == null);
        check(check.observe("workbench", "07:58:43", 2200) == null);
        check(check.observe("workbench", "07:58:43", 2700) == null);
        check(check.observe("workbench", "307:58:42", 3200) == 28722L);
        check.resetSamples();
        check(!check.takeBackAction("workbench", false));
        check(check.observe("workbench", "07:58:41", 4100) == null);
        check(check.observe("workbench", "05:5732", 4500) == null);
        check(check.observe("workbench", "0557:31", 5500) == 21451L);
        check(check.observe("workbench", "05:57:88", 6400) == null);
        check(check.observe("workbench", "05:77:32", 6500) == null);
        check(check.observe("workbench", "05:57:30", 10100) == null);
        check(check.observe("workbench", "05:57:31", 11100) == null);
        check(check.observe("workbench", "05：57：30", 11900) == 21450L);
        check(check.observe("workbench", "05:57-29", 12900) == 21449L);
        check(check.observe("workbench", "055728", 13900) == 21448L);
        System.out.println("ProductionCheckTest passed " + cases);
    }
}
