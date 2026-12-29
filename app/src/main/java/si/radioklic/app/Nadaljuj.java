package si.radioklic.app;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Po petih minutah pavze zamenja predvajalnik na zaklenjenem zaslonu z navadnim obvestilom, ki ga sistem ne odstrani. */
public class Nadaljuj extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) { RadioService.mirno(c); }
}
