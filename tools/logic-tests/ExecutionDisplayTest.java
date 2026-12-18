import com.xiaoti.auto.automation.AutomationRunner.State;
import com.xiaoti.auto.automation.RunProgress;
import com.xiaoti.auto.automation.RunnerPolicy.PauseReason;
import com.xiaoti.auto.ui.ExecutionDisplay;
import com.xiaoti.auto.ui.ExecutionDisplayKt;
import java.util.List;

public class ExecutionDisplayTest {
    static ExecutionDisplay render(RunProgress progress, String mode) {
        return ExecutionDisplayKt.executionDisplay(new State(progress,
            mode.equals("failed"), mode.equals("stop"), List.of("run","pause","help").contains(mode),
            "", "", "", "防具台-动态选道具", "", 4, 20, "原因", List.of(), 9,
            mode.equals("done"), mode.equals("partial") ? 1 : 0, 0f, "",
            mode.equals("help"), mode.equals("pause"), PauseReason.NONE, 1, false));
    }

    static void check(boolean valid) { if (!valid) throw new AssertionError(); }

    public static void main(String[] args) {
        RunProgress target = new RunProgress("B · 2/2", "切换账号", List.of(), "", "核对登录");
        RunProgress station = target.atStage("防具台", "b", List.of("a","b","c"));
        check(render(target,"run").getTitle().equals("目标 B · 2/2 · 切换账号"));
        check(render(target,"run").getSummary().equals("核对登录"));
        check(render(station,"run").getTitle().equals("B · 2/2 · 防具台 · 2/3"));
        check(render(station,"run").getSummary().equals("查找制造物品"));
        check(render(station,"pause").getTitle().startsWith("已暂停"));
        check(render(station,"help").getSummary().equals("原因"));
        check(render(station,"failed").getTitle().equals("执行中断"));
        check(render(station,"partial").getTitle().equals("本轮部分完成"));
        check(render(station,"stop").getTitle().equals("已停止"));
        check(render(station,"done").getTitle().equals("本轮已完成"));
        check(render(station,"idle") == null);
        System.out.println("ExecutionDisplay OK");
    }
}
