package nav.dash;

import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class AutoStartReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
        
        if (device != null && action != null) {
            try {
                String name = device.getName();
                // Triggers when Pixel pairs with the Himalayan's Bluetooth module
                if (name != null && (name.startsWith("RE_") || name.toUpperCase().contains("ROYAL ENFIELD"))) {
                    if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                        Log.i("DashNav", "Bike connected via Bluetooth! Auto-starting DashService.");
                        context.startForegroundService(new Intent(context, DashService.class));
                    } 
                    else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                        Log.i("DashNav", "Bike disconnected! Stopping DashService.");
                        context.startForegroundService(new Intent(context, DashService.class).putExtra("stop", true));
                    }
                }
            } catch (SecurityException e) {
                Log.e("DashNav", "Missing Bluetooth permission", e);
            }
        }
    }
}
