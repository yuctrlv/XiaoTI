import com.xiaoti.auto.ui.OverlayControls;
import com.xiaoti.auto.ui.OverlayAction;
import java.util.Arrays;
import java.util.List;
import static com.xiaoti.auto.ui.OverlayAction.*;

public class OverlayControlsTest {
    private static final OverlayControls controls = OverlayControls.INSTANCE;
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }
    private static void expect(boolean ready, boolean preview, boolean running,
                               boolean waiting, boolean switching, OverlayAction... expected) {
        List<OverlayAction> actual = controls.actions(ready, preview, running, waiting, switching);
        if (!actual.equals(Arrays.asList(expected))) throw new AssertionError(actual);
    }
    public static void main(String[] args) {
        expect(false, false, false, false, false, HOME);
        expect(true, false, false, false, false, SHOW, HOME);
        expect(true, true, false, false, false, HIDE, HOME);
        expect(true, true, true, false, false, HIDE, PAUSE, STOP);
        expect(true, false, true, true, false, SHOW, RESUME, STOP);
        expect(true, true, true, true, false, HIDE, RESUME, STOP);
        expect(true, false, true, false, true, SHOW, STOP);
        expect(false, false, true, false, true, STOP);
        expect(true, true, true, true, true, HIDE, RESUME, STOP);
        for (int width : new int[]{62,284,348}) {
            check(controls.edge(400,width,false,6)==6);
            check(controls.edge(400,width,true,6)==394-width);
        }
        check(controls.edge(320,348,true,6)==0);
        check(controls.edge(320,316,false,6)==2);
        System.out.println("Overlay controls and edge checks passed");
    }
}
