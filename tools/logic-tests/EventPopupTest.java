import com.xiaoti.auto.automation.EventPopup;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;

public class EventPopupTest {
    static int count;
    static void check(boolean ok) {
        if (!ok) throw new AssertionError("case " + (count+1));
        count++;
    }
    static EventPopup.Target detect(EventPopup p, BufferedImage im) {
        int w = im.getWidth()/6, h = im.getHeight()/5;
        return p.locate(im.getRGB(im.getWidth()-w,0,w,h,null,0,w),w,h,im.getHeight());
    }
    public static void main(String[] args) throws Exception {
        EventPopup p = new EventPopup();
        String step = "rule_ocr_enter_blacksite", ad = "阿萨拉暖冬节\n收集平安果兑换限定藏品！\n参与主题活动领限定外观！";
        check(p.eligible(step,ad));
        check(p.eligible("rule_ocr_enter_hazard", ad));
        check(p.eligible(step,"夏日狂欢\n累计签到领取奖励"));
        for (String danger : new String[]{"安全验证","确认购买","授权登录","特勤处","仓库空间不足"})
            check(!p.eligible(step,ad+danger));
        check(!p.eligible("rule_produce",ad));
        check(p.eligible(step,""));
        check(p.eligible(step,"2026 NEW SEASON"));
        check(p.eligible(step,"雪夜来信"));
        check(!p.eligible(step,"行前备战 仓库"));
        check(!p.eligible(step,"基础设置"));
        check(!p.eligible(step,"Unreal Engine"));
        BufferedImage frame = new BufferedImage(1600,726,BufferedImage.TYPE_INT_RGB);
        check(detect(p,frame)==null);
        Graphics2D g=frame.createGraphics();
        g.setColor(Color.WHITE);
        g.setStroke(new BasicStroke(2));
        g.drawLine(1508,39,1532,59);
        g.drawLine(1508,59,1532,39);
        check(detect(p,frame)==null);
        g.drawRect(1497,26,46,46);
        EventPopup.Target x=detect(p,frame);
        check(x!=null);
        EventPopup poster = new EventPopup();
        check(!poster.confirm(x,"",1000L));
        check(poster.confirm(x,"",1250L));
        check(!poster.confirm(x,"",1750L));
        check(!poster.confirm(x,"",2000L));
        // 超过点击校验窗口后仍须保持停手，不能靠重试解除拦截。
        check(!poster.confirm(x,"",6500L));
        check(!poster.confirm(x,"",6800L));
        EventPopup stacked = new EventPopup();
        check(!stacked.confirm(x,"",1000L));
        check(stacked.confirm(x,"",1300L));
        check(!stacked.confirm(null,"",1900L));
        check(!stacked.confirm(x,"雪夜来信",2200L));
        check(stacked.confirm(x,"雪夜来信",2500L));
        check(!p.confirm(x,ad));
        check(!p.confirm(null,""));
        check(!p.confirm(x,ad));
        check(p.confirm(x,ad));
        check(!p.confirm(x,ad) && !p.confirm(x,ad));
        EventPopup delayed = new EventPopup();
        check(!delayed.confirm(x,ad,1000L));
        check(!delayed.confirm(x,ad,5000L));
        check(!delayed.confirm(x,"其他活动领取奖励",5500L));
        check(delayed.confirm(x,"其他活动领取奖励",6000L));
        g.copyArea(1490,20,60,60,-80,0);
        g.dispose();
        check(detect(p,frame)==null);
        for(String path:args) {
            BufferedImage src=ImageIO.read(new File(path));
            for(int width:new int[]{1600,1280,1920,960}) {
                int height=Math.round(726f*width/1600);
                BufferedImage scaled=new BufferedImage(width,height,BufferedImage.TYPE_INT_RGB);
                g=scaled.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(src,0,0,width,height,null);
                g.dispose();
                EventPopup.Target t=detect(p,scaled);
                System.out.println(width+" "+t);
                check(t!=null && Math.abs(width-width/6+t.getX()-width*.95)<4 && Math.abs(t.getY()-height*.067)<4);
            }
        }
        System.out.println(count+" popup checks passed");
    }
}
