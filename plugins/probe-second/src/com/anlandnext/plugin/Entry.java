package com.anlandnext.plugin;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import com.anlandnext.awl.plugin.AwlPlugin;
import org.json.JSONObject;
/** Test-only dex for native control routing and chained keyboard filters. */
public final class Entry implements AwlPlugin {
    int starts,stops,clicks,keys;
    public String id(){return "probe-second";}
    public String title(android.content.Context context){return "Plugin test 2";}
    public void register(Registration r){
        r.value("awl:probe-second:stats",()->starts+","+stops+","+clicks+","+keys);
        r.dependsOn("awl:probe-group","awl:probe-second");
        r.service("awl:probe-second",host->new Service(){
            public void start(JSONObject args){
                starts++;
                Button button=new Button(host.activity());button.setText("Probe 2");button.setZ(10);
                button.setOnClickListener(v->clicks++);
                FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(220,220);lp.leftMargin=80;lp.topMargin=160;
                host.view(button,lp);
                // A higher non-consuming control must allow the lower button to handle touches.
                View transparent=new View(host.activity());transparent.setZ(20);transparent.setOnTouchListener((v,e)->false);
                FrameLayout.LayoutParams tp=new FrameLayout.LayoutParams(40,40);tp.leftMargin=120;tp.topMargin=200;host.view(transparent,tp);
                host.keyboard(event->{
                    keys++;
                    if(event.getKeyCode()==KeyEvent.KEYCODE_X)return null;
                    if(event.getKeyCode()!=KeyEvent.KEYCODE_B)return event;
                    return new KeyEvent(event.getDownTime(),event.getEventTime(),event.getAction(),KeyEvent.KEYCODE_C,
                        event.getRepeatCount(),event.getMetaState(),event.getDeviceId(),0,event.getFlags(),event.getSource());
                });
            }
            public void stop(){stops++;} // Host must remove controls/hooks even without explicit handles.
        });
    }
}
