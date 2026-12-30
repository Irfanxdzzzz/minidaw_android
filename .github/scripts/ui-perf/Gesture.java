package qa.minidaw.input;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;

/** Shell-started, self-targeted instrumentation; no hooks in the app under test. */
public final class Gesture extends Instrumentation {
    private Bundle args;
    @Override public void onCreate(Bundle arguments) { super.onCreate(arguments); args=arguments; start(); }
    private int arg(String key) { return Integer.parseInt(args.getString(key)); }
    @Override public void onStart() {
        Bundle result=new Bundle();
        try {
            UiAutomation ui=getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
            boolean pinch="pinch".equals(args.getString("kind"));
            int x=arg("x"), y=arg("y"), a=arg("a"), b=arg("b");
            int x2=arg("x2"), y2=arg("y2");
            long down=SystemClock.uptimeMillis();
            event(ui,down,MotionEvent.ACTION_DOWN,1,pinch?x-a:x,y,x+a,y);
            if(pinch)event(ui,down,MotionEvent.ACTION_POINTER_DOWN|(1<<8),2,x-a,y,x+a,y);
            for(int i=1;i<=36;i++) {
                SystemClock.sleep(Math.max(0,down+i*16-SystemClock.uptimeMillis()));
                float t=i/36f, d=a+t*(b-a);
                event(ui,down,MotionEvent.ACTION_MOVE,pinch?2:1,pinch?x-d:x+(x2-x)*t,pinch?y:y+(y2-y)*t,x+d,y);
            }
            if(pinch)event(ui,down,MotionEvent.ACTION_POINTER_UP|(1<<8),2,x-b,y,x+b,y);
            event(ui,down,MotionEvent.ACTION_UP,1,pinch?x-b:x2,pinch?y:y2,0,0);
            result.putString("window",down+","+SystemClock.uptimeMillis());
            finish(-1,result);
        } catch(Throwable t) { result.putString("failure",t.toString());finish(0,result); }
    }
    private static void event(UiAutomation ui,long down,int action,int count,float x,float y,float x2,float y2) {
        MotionEvent.PointerProperties[] props=new MotionEvent.PointerProperties[count];
        MotionEvent.PointerCoords[] coords=new MotionEvent.PointerCoords[count];
        for(int i=0;i<count;i++) {
            props[i]=new MotionEvent.PointerProperties();props[i].id=i;props[i].toolType=MotionEvent.TOOL_TYPE_FINGER;
            coords[i]=new MotionEvent.PointerCoords();coords[i].x=i==0?x:x2;coords[i].y=i==0?y:y2;
            coords[i].pressure=1;coords[i].size=1;
        }
        MotionEvent e=MotionEvent.obtain(down,SystemClock.uptimeMillis(),action,count,props,coords,0,0,1,1,0,0,InputDevice.SOURCE_TOUCHSCREEN,0);
        try { if(!ui.injectInputEvent(e,false))throw new IllegalStateException("Input injection rejected"); }
        finally{e.recycle();}
    }
}
