import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import java.lang.reflect.Method;

/** Root app_process test helper: inject real Android multi-contact touchscreen events. */
public final class AwlTouchpadInject {
    static Object input;
    static Method inject;
    static long down;
    static void send(int action, float... xy) throws Exception {
        int n=xy.length/2;
        MotionEvent.PointerProperties[] props=new MotionEvent.PointerProperties[n];
        MotionEvent.PointerCoords[] coords=new MotionEvent.PointerCoords[n];
        for(int i=0;i<n;i++){
            props[i]=new MotionEvent.PointerProperties();props[i].id=i;props[i].toolType=MotionEvent.TOOL_TYPE_FINGER;
            coords[i]=new MotionEvent.PointerCoords();coords[i].x=xy[i*2];coords[i].y=xy[i*2+1];coords[i].pressure=1;coords[i].size=.1f;
        }
        long now=SystemClock.uptimeMillis();if(action==0)down=now;
        MotionEvent e=MotionEvent.obtain(down,now,action,n,props,coords,0,0,1,1,0,0,InputDevice.SOURCE_TOUCHSCREEN,0);
        boolean ok=(Boolean)inject.invoke(input,e,2);e.recycle();if(!ok)throw new RuntimeException("inject failed");
    }
    static void pause(int ms){SystemClock.sleep(ms);}
    static void tap()throws Exception{send(0,400,900);pause(50);send(1,400,900);}
    public static void main(String[] args)throws Exception{
        Class<?> cls=Class.forName("android.hardware.input.InputManagerGlobal");
        input=cls.getMethod("getInstance").invoke(null);
        inject=cls.getMethod("injectInputEvent",android.view.InputEvent.class,int.class);
        String mode=args[0];
        switch(mode){
        case "tap":tap();break;
        case "double":tap();pause(100);tap();break;
        case "move":case "drag":case "cancel":
            send(0,400,900);if(!mode.equals("move")){pause(550);send(2,400,900);}
            for(int i=1;i<=12;i++){pause(20);send(2,400+i*12,900+i*4);}
            send(mode.equals("cancel")?3:1,544,948);break;
        case "right":
            send(0,400,900);pause(20);send(5|(1<<8),400,900,600,900);pause(70);
            send(6|(1<<8),400,900,600,900);pause(20);send(1,400,900);break;
        case "scroll":case "pinch":
            send(0,400,900);pause(20);send(5|(1<<8),400,900,600,900);
            for(int i=1;i<=14;i++){pause(25);if(mode.equals("scroll"))send(2,400,900+i*12,600,900+i*12);else send(2,400-i*10,900,600+i*10,900);}
            if(mode.equals("scroll")){send(6|(1<<8),400,1068,600,1068);send(1,400,1068);}
            else{send(6|(1<<8),260,900,740,900);send(1,260,900);}break;
        case "three":
            send(0,400,900);send(5|(1<<8),400,900,600,900);send(5|(2<<8),400,900,600,900,500,1100);
            for(int i=1;i<=8;i++){pause(25);send(2,400+i*8,900,600+i*8,900,500+i*8,1100);}
            send(6|(2<<8),464,900,664,900,564,1100);send(6|(1<<8),464,900,664,900);send(1,464,900);break;
        case "scrollthree":
            send(0,400,900);send(5|(1<<8),400,900,600,900);
            for(int i=1;i<=8;i++){pause(25);send(2,400,900+i*12,600,900+i*12);}
            send(5|(2<<8),400,996,600,996,500,1100);pause(30);
            send(3,400,996,600,996,500,1100);break;
        case "pinchcancel":
            send(0,400,900);send(5|(1<<8),400,900,600,900);
            send(2,260,900,740,900);pause(30);send(3,260,900,740,900);break;
        case "draghold":
            send(0,400,900);pause(550);send(2,400,900);send(2,440,920);break;
        case "scrollhold":
            send(0,400,900);send(5|(1<<8),400,900,600,900);
            send(2,400,960,600,960);break;
        case "threehold":
            send(0,400,900);send(5|(1<<8),400,900,600,900);
            send(5|(2<<8),400,900,600,900,500,1100);break;
        case "down":send(0,400,900);break;
        case "up":send(1,400,900);break;
        default:throw new IllegalArgumentException(mode);
        }
    }
}
