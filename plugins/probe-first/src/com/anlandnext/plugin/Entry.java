package com.anlandnext.plugin;
import android.os.ParcelFileDescriptor;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import com.anlandnext.awl.plugin.AwlPlugin;
import java.io.File;
import org.json.JSONObject;
/** Test-only dex for native control routing, chained keyboard filters and service fds. */
public final class Entry implements AwlPlugin {
    int starts,stops,clicks,keys;
    public String id(){return "probe-first";}
    public String title(android.content.Context context){return "Plugin test 1";}
    public void register(Registration r){
        r.value("awl:probe-first:stats",()->starts+","+stops+","+clicks+","+keys);
        r.dependsOn("awl:probe-group","awl:probe-first");
        r.service("awl:probe-first",host->new Probe(host));
    }
    private final class Probe implements Service,FdRequestHandler {
        private final Session host;
        Probe(Session host){this.host=host;}
        public void start(JSONObject args){
            starts++;
            Button button=new Button(host.activity());button.setText("Probe 1");button.setZ(5);
            button.setOnClickListener(v->clicks++);
            FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(220,220);lp.leftMargin=40;lp.topMargin=120;
            host.view(button,lp);
            // A higher non-consuming control must allow the lower button to handle touches.
            View transparent=new View(host.activity());transparent.setZ(20);transparent.setOnTouchListener((v,e)->false);
            FrameLayout.LayoutParams tp=new FrameLayout.LayoutParams(40,40);tp.leftMargin=120;tp.topMargin=200;host.view(transparent,tp);
            host.keyboard(event->{
                keys++;
                if(event.getKeyCode()==KeyEvent.KEYCODE_X)return null;
                if(event.getKeyCode()!=KeyEvent.KEYCODE_A)return event;
                return new KeyEvent(event.getDownTime(),event.getEventTime(),event.getAction(),KeyEvent.KEYCODE_B,
                    event.getRepeatCount(),event.getMetaState(),event.getDeviceId(),0,event.getFlags(),event.getSource());
            });
        }
        public void stop(){stops++;} // Host must remove controls/hooks even without explicit handles.
        public int fd(String key) throws Exception {
            if(!key.equals("probe"))return -1;
            return ParcelFileDescriptor.open(new File("/dev/zero"),ParcelFileDescriptor.MODE_READ_ONLY).detachFd();
        }
    }
}
