import android.content.Context;
import android.content.ContextWrapper;
import com.xiaoti.auto.automation.RunLog;
import com.xiaoti.auto.automation.ErrorSnapshotStore;
import java.io.File;
import java.util.List;

// Run twice in a dedicated temporary directory, with "write" then "read".
public class RoundHistoryTest extends ContextWrapper {
    final File root;
    RoundHistoryTest(String path) { super(null); root = new File(path); }
    public Context getApplicationContext() { return this; }
    public File getFilesDir() { return root; }
    public File getExternalFilesDir(String type) { return null; }
    static void check(boolean valid) { if (!valid) throw new AssertionError(); }
    public static void main(String[] args) throws Exception {
        RoundHistoryTest ctx = new RoundHistoryTest(args[0]);
        RunLog log = RunLog.INSTANCE;
        log.init(ctx, true);
        ErrorSnapshotStore snapshots = ErrorSnapshotStore.INSTANCE;
        if (args[1].equals("write")) {
            log.beginRound(1);
            log.locate("A · 防具台");
            android.graphics.Bitmap source = android.graphics.Bitmap.createBitmap(64,32,android.graphics.Bitmap.Config.ARGB_8888);
            java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
            check(source.compress(android.graphics.Bitmap.CompressFormat.JPEG,80,buffer));
            byte[] data = buffer.toByteArray();
            source.recycle();
            snapshots.observe(data, "QQ授权");
            check(snapshots.save(ctx, data).isEmpty());
            for (int i=0; i<11; i++) {
                snapshots.observe(data,"防具台");
                check(!snapshots.save(ctx,data).isEmpty());
                Thread.sleep(15);
            }
            Thread.sleep(320);
            snapshots.observe(data,"头盔");
            String path = snapshots.save(ctx,data);
            check(snapshots.replay(path).size() == 2);
            check(snapshots.dir(ctx).listFiles(f -> f.getName().endsWith(".jpg")).length == 10);
            log.record(RunLog.Kind.TASK,"","","选品失败",-1,path);
            for (int i=0; i<650; i++) log.record(RunLog.Kind.ACT,"","","动作"+i,-1,"");
            log.finishRound("部分完成");
            log.beginRound(2);
            log.finishRound("第二轮结束");

            File file = new File(ctx.root,"run.log");
            int attempts = 0;
            while (!file.exists() || !new String(java.nio.file.Files.readAllBytes(file.toPath())).contains("第二轮结束")) {
                check(++attempts <= 200);
                Thread.sleep(30);
            }
        }
        List<RunLog.Round> rounds = log.getRounds().getValue();
        check(rounds.size() == 2);
        check(rounds.get(0).getEvents().get(1).getText().equals("第二轮结束"));
        List<RunLog.Entry> older = rounds.get(1).getEvents();
        check(older.size() <= 500);
        check(older.get(1).getText().equals("A · 防具台 · 选品失败"));
        check(snapshots.replay(older.get(1).getImagePath()).size()==2);
        for (File frame : snapshots.replay(older.get(1).getImagePath())) {
            android.graphics.Bitmap decoded = android.graphics.BitmapFactory.decodeFile(frame.getPath());
            check(decoded != null && decoded.getWidth() == 64);
            decoded.recycle();
        }
        check(log.getEntries().getValue().size()==400);
        System.out.println("Round history OK: "+args[1]);
    }
}
