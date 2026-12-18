import com.xiaoti.auto.automation.HarvestTiming;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.TimeZone;

public class HarvestTimingTest {
    static final HarvestTiming timing = HarvestTiming.INSTANCE;
    static long at(int hour, int minute) {
        return LocalDate.of(2026, 12, 18).atTime(hour, minute)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }
    static void check(long expected, long actual) {
        if (expected != actual) throw new AssertionError(expected + " != " + actual);
    }
    public static void main(String[] args) {
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Shanghai"));
        long now = at(3, 37), finish = at(4, 9), morning = at(8, 0);
        check(0, timing.trigger(false, true, 0, now, false, 1, 8));
        check(0, timing.trigger(true, false, 0, now, true, 1, 8));
        if (!timing.isLegacyInterval("固定间隔 8h") || !timing.isLegacyInterval("备用间隔")
                || timing.isLegacyInterval("识别最短倒计时") || timing.isLegacyInterval(null))
            throw new AssertionError("legacy alarm migration");
        check(0, timing.trigger(false, false, finish, now, true, 1, 8));
        check(finish, timing.trigger(false, true, finish, now, false, 1, 8));
        check(morning, timing.trigger(true, false, finish, now, true, 1, 8));
        check(finish, timing.trigger(true, false, finish, now, false, 1, 8));
        check(morning, timing.trigger(true, false, morning, now, true, 1, 8));
        check(morning, timing.trigger(true, false, at(1, 0), at(0, 1), true, 1, 8));
        check(at(0, 59), timing.trigger(true, false, at(0, 59), at(0, 1), true, 1, 8));
        check(at(6, 0), timing.trigger(true, false, finish, at(6, 0), false, 1, 8));
        System.out.println("11 harvest timing checks passed");
    }
}
