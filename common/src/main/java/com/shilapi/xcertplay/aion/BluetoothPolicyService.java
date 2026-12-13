package com.shilapi.xcertplay.aion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.IBinder;
import android.os.SystemClock;
import android.media.AudioManager;
import android.provider.Settings;

@android.annotation.TargetApi(27)
public final class BluetoothPolicyService extends Service {
    static final String PREF="bluetooth-phone-only",ENABLED="enabled",ADDRESS="address",NAME="name",STATUS="status";
    static final String AUTO_DIPLAY="auto-diplay",LAUNCH_STATUS="diplay-launch-status";
    static final String AUTO_PHONE="auto-phone-after-carplay";
    private static final String CHANNEL="bluetooth-phone-only";
    private final Handler handler=new Handler();
    private BluetoothProfiles profiles;
    private BluetoothMusicRecovery recovery;
    private long waitUntil;
    private SharedPreferences prefs;
    private long lastAttempt;
    private int attempts;
    private long lastPhoneAttempt;
    private int phoneAttempts;
    private boolean registered,evaluating;
    private String lastStatus="";
    static SharedPreferences preferences(Context c){return c.getSharedPreferences(PREF,Context.MODE_PRIVATE);}
    private static boolean anyEnabled(SharedPreferences p){return p.getBoolean(ENABLED,false)||p.getBoolean(AUTO_PHONE,false);}
    public static boolean autoPhoneEnabled(Context c){return preferences(c).getBoolean(AUTO_PHONE,false);}
    public static boolean hasSelectedPhone(Context c){return BluetoothAdapter.checkBluetoothAddress(preferences(c).getString(ADDRESS,""));}
    public static void setAutoPhoneEnabled(Context c,boolean enabled){
        if(enabled && !hasSelectedPhone(c))return;
        preferences(c).edit().putBoolean(AUTO_PHONE,enabled).apply();
        if(anyEnabled(preferences(c)))startIfEnabled(c);else c.stopService(new Intent(c,BluetoothPolicyService.class));
    }
    static void startIfEnabled(Context c){if(com.shilapi.xcertplay.AionIntegration.enabled(c) && com.shilapi.xcertplay.AionIntegration.supported() && anyEnabled(preferences(c)))c.startForegroundService(new Intent(c,BluetoothPolicyService.class));}
    private final Runnable periodic=new Runnable(){public void run(){evaluate();if(anyEnabled(prefs))handler.postDelayed(this,15000);}};
    private final BroadcastReceiver receiver=new BroadcastReceiver(){public void onReceive(Context c,Intent i){
        if(BluetoothAdapter.ACTION_STATE_CHANGED.equals(i.getAction()) && i.getIntExtra(BluetoothAdapter.EXTRA_STATE,-1)==BluetoothAdapter.STATE_ON)profiles.open();
        handler.postDelayed(()->evaluate(),1000);
    }};
    @Override public void onCreate(){
        super.onCreate();prefs=preferences(this);
        recovery=new BluetoothMusicRecovery(this,handler);
        NotificationManager nm=(NotificationManager)getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL,"蓝牙连接自动管理",NotificationManager.IMPORTANCE_LOW));
        Intent open=new Intent(this,BluetoothMediaActivity.class);
        PendingIntent content=PendingIntent.getActivity(this,31,open,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop=PendingIntent.getService(this,32,new Intent(this,BluetoothPolicyService.class).setAction("stop"),PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        startForeground(31,new Notification.Builder(this,CHANNEL).setSmallIcon(android.R.drawable.ic_lock_silent_mode).setContentTitle("蓝牙连接自动管理已开启").setContentText("按保存的媒体和通话策略处理所选手机；点击查看或停用").setContentIntent(content).setOngoing(true).addAction(android.R.drawable.ic_menu_close_clear_cancel,"停用",stop).build());
        profiles=new BluetoothProfiles(this,()->evaluate());
        IntentFilter f=new IntentFilter();f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);f.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);f.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        f.addAction("android.bluetooth.a2dp-sink.profile.action.CONNECTION_STATE_CHANGED");f.addAction("android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED");
        registerReceiver(receiver,f);registered=true;if(com.shilapi.xcertplay.AionIntegration.supported())profiles.open();
    }
    @Override public int onStartCommand(Intent i,int flags,int startId){
        if(i!=null && "stop".equals(i.getAction())){prefs.edit().putBoolean(ENABLED,false).putBoolean(AUTO_PHONE,false).putString(STATUS,"已停用自动处理，可在原车设置中重新勾选媒体或通话").commit();stopSelf();return START_NOT_STICKY;}
        if(!anyEnabled(prefs)){stopSelf();return START_NOT_STICKY;}
        handler.removeCallbacks(periodic);handler.post(periodic);return START_STICKY;
    }
    private void status(String value){if(!value.equals(lastStatus)){lastStatus=value;prefs.edit().putString(STATUS,value).apply();android.util.Log.i("CarBtOnly",value);}}
    private void fail(String value){prefs.edit().putBoolean(ENABLED,false).putBoolean(AUTO_PHONE,false).putString(STATUS,"已停止自动处理："+value).commit();android.util.Log.e("CarBtOnly",value);stopSelf();}
    private void evaluate(){
        if(evaluating || profiles==null || !com.shilapi.xcertplay.AionIntegration.supported() || !anyEnabled(prefs))return;evaluating=true;
        try{
            if(profiles.adapter==null){fail("没有蓝牙适配器");return;}
            if(!profiles.adapter.isEnabled()){status("等待车机蓝牙开启");return;}
            BluetoothDevice target=profiles.bonded(prefs.getString(ADDRESS,""));
            if(target==null){fail("所选手机已不在配对列表，请重新选择");return;}
            int phone=profiles.state(true,target),media=profiles.state(false,target);
            if(!profiles.error.isEmpty()){fail(profiles.error);return;}
            boolean ready=com.shilapi.xcertplay.AionIntegration.carPlayReady();
            boolean autoPhone=prefs.getBoolean(AUTO_PHONE,false);
            boolean mediaWanted=BluetoothRule.shouldDisconnect(prefs.getBoolean(ENABLED,false),true,phone,media) ||
                (prefs.getBoolean(ENABLED,false) && autoPhone && ready && (media==1 || media==2));
            if(ready && (mediaWanted || (autoPhone && phone==2))){
                long now=SystemClock.elapsedRealtime();
                if(recovery.waitForPlayback()){
                    waitUntil=now+1800;
                    handler.postDelayed(this::evaluate,1800);
                }
                if(now<waitUntil)return;
            }
            if(!mediaWanted){
                if(media==0)attempts=0;
                if(phone==0)phoneAttempts=0;
                AudioManager audio=(AudioManager)getSystemService(AUDIO_SERVICE);
                boolean callActive=audio==null || audio.getMode()!=AudioManager.MODE_NORMAL;
                if(BluetoothRule.shouldDisconnectPhone(autoPhone,ready,callActive,phone)){
                    long now=SystemClock.elapsedRealtime();
                    if(lastPhoneAttempt!=0 && now-lastPhoneAttempt<15000)return;
                    if(phoneAttempts>=3){prefs.edit().putBoolean(AUTO_PHONE,false).apply();status("同步通话多次未能关闭，已停用该策略；请查看原车设置");if(!anyEnabled(prefs))stopSelf();return;}
                    lastPhoneAttempt=now;phoneAttempts++;
                    boolean accepted=recovery.disconnect(profiles,target,true);
                    status(accepted?"CarPlay 已连接，已请求关闭所选手机同步通话，正在确认":"系统未接受同步通话关闭请求，将再次检查");
                    handler.postDelayed(()->evaluate(),1800);return;
                }
                if(autoPhone){status("电话："+BluetoothProfiles.label(phone)+"；媒体："+BluetoothProfiles.label(media)+(ready?(callActive?"。通话中，暂不改变连接":"。CarPlay 已连接") :"。等待 CarPlay 连接后关闭同步通话"));return;}
                status("电话："+BluetoothProfiles.label(phone)+"；媒体："+BluetoothProfiles.label(media)+(phone==2 && media==0?"。仅保留电话，处理完成":"。等待所选手机电话连接"));return;
            }
            long now=SystemClock.elapsedRealtime();if(lastAttempt!=0 && now-lastAttempt<15000)return;
            if(attempts>=3){fail("媒体多次未能断开，请查看原车设置");return;}
            lastAttempt=now;attempts++;
            boolean accepted=recovery.disconnect(profiles,target,false);
            status(accepted?"已请求关闭所选手机媒体，正在确认电话与媒体状态":"系统未接受媒体关闭请求，将再次检查");
            handler.postDelayed(()->evaluate(),1800);
        }catch(Exception e){fail(BluetoothProfiles.message(e));}finally{evaluating=false;}
    }
    @Override public void onDestroy(){recovery.cancel();handler.removeCallbacksAndMessages(null);if(registered)unregisterReceiver(receiver);if(profiles!=null)profiles.close();stopForeground(true);super.onDestroy();}
    @Override public IBinder onBind(Intent i){return null;}
}
