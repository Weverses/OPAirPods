// SPDX-License-Identifier: GPL-3.0-or-later
package com.tlsu.pods;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.ParcelUuid;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Reconnect/select audio without modifying the user's connection policies.
 * Remote handoff never disconnects these profiles in the native integration. */
final class AudioLinks {
    private static final ParcelUuid AIRPODS = ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a");
    private static final AudioAttributes MEDIA = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build();
    private AudioLinks() {}

    static boolean pairedAirPods(BluetoothDevice device) {
        try {
            if (device == null || device.getBondState() != BluetoothDevice.BOND_BONDED) return false;
            ParcelUuid[] uuids = device.getUuids();
            if (uuids != null) for (ParcelUuid uuid : uuids) if (AIRPODS.equals(uuid)) return true;
        } catch (SecurityException ignored) {}
        return false;
    }

    static boolean usingBuiltInOutput(Context context) {
        AudioManager audio = context.getSystemService(AudioManager.class);
        if (audio == null) return false;
        var outputs = audio.getAudioDevicesForAttributes(MEDIA);
        return !outputs.isEmpty() && outputs.stream().allMatch(device ->
                device.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                        || device.getType() == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
    }
    /** One nonblocking media-route step. Recheck cancellation inside the profile
     * callback, where the actual side effect happens, not just at submission. */
    static CompletableFuture<Boolean> prepare(Context context,BluetoothDevice device,java.util.function.BooleanSupplier valid){
        BluetoothAdapter adapter=BluetoothAdapter.getDefaultAdapter();
        CompletableFuture<Boolean> result=new CompletableFuture<>();
        boolean accepted=adapter.getProfileProxy(context,new BluetoothProfile.ServiceListener(){
            @Override public void onServiceConnected(int id,BluetoothProfile proxy){
                try{
                    if(result.isDone()||!valid.getAsBoolean())throw new IOException("音频切换已取消");
                    int state=proxy.getConnectionState(device);
                    if(state==BluetoothProfile.STATE_DISCONNECTED){
                        if(!valid.getAsBoolean())throw new IOException("音频切换已取消");
                        if(Boolean.FALSE.equals(Reflect.call(proxy,"connect",new Class[]{BluetoothDevice.class},device)))throw new IOException("系统拒绝接通音频");
                    }
                    if(state==BluetoothProfile.STATE_CONNECTED){
                        if(!valid.getAsBoolean())throw new IOException("音频切换已取消");
                        if(!device.equals(Reflect.call(proxy,"getActiveDevice",new Class[0])))
                            Reflect.call(proxy,"setActiveDevice",new Class[]{BluetoothDevice.class},device);
                        result.complete(device.equals(Reflect.call(proxy,"getActiveDevice",new Class[0])));
                    }else result.complete(false);
                }catch(Exception e){result.completeExceptionally(e);}
                finally{adapter.closeProfileProxy(id,proxy);}
            }
            @Override public void onServiceDisconnected(int id){result.completeExceptionally(new IOException("系统音频服务已断开"));}
        },BluetoothProfile.A2DP);
        if(!accepted)result.completeExceptionally(new IOException("系统音频服务不可用"));
        return result.orTimeout(3,TimeUnit.SECONDS);
    }
    /** Connected/active does not imply AVDTP is streaming after remote suspend. */
    static CompletableFuture<Boolean> streaming(Context context,BluetoothDevice device,java.util.function.BooleanSupplier valid){
        BluetoothAdapter adapter=BluetoothAdapter.getDefaultAdapter();
        CompletableFuture<Boolean> result=new CompletableFuture<>();
        boolean accepted=adapter.getProfileProxy(context,new BluetoothProfile.ServiceListener(){
            @Override public void onServiceConnected(int id,BluetoothProfile proxy){
                try{
                    if(result.isDone()||!valid.getAsBoolean())throw new IOException("音频切换已取消");
                    result.complete(proxy.getConnectionState(device)==BluetoothProfile.STATE_CONNECTED
                            &&device.equals(Reflect.call(proxy,"getActiveDevice",new Class[0]))
                            &&Boolean.TRUE.equals(Reflect.call(proxy,"isA2dpPlaying",new Class[]{BluetoothDevice.class},device)));
                }catch(Exception e){result.completeExceptionally(e);}
                finally{adapter.closeProfileProxy(id,proxy);}
            }
            @Override public void onServiceDisconnected(int id){result.completeExceptionally(new IOException("系统音频服务已断开"));}
        },BluetoothProfile.A2DP);
        if(!accepted)result.completeExceptionally(new IOException("系统音频服务不可用"));
        return result.orTimeout(3,TimeUnit.SECONDS);
    }
    /** A running game never stops its AudioTrack, so HAL may retain remote
     * suspend. A local suspend/resume lets HAL close/restart the transport;
     * it sends no media keys and changes no player state. */
    static CompletableFuture<Void> restartStream(Context context,java.util.function.BooleanSupplier valid){
        CompletableFuture<Void> result=new CompletableFuture<>();
        android.media.AudioManager audio=context.getSystemService(android.media.AudioManager.class);
        try{
            if(audio==null||!valid.getAsBoolean())throw new IOException("音频切换已取消");
            Reflect.call(audio,"setA2dpSuspended",new Class[]{boolean.class},true);
            // Always release our temporary suspension, including cancellation.
            Runnable release=()->{
                try{Reflect.call(audio,"setA2dpSuspended",new Class[]{boolean.class},false);result.complete(null);}
                catch(Exception e){result.completeExceptionally(e);}
            };
            if(!new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(release,150))release.run();
        }catch(Exception e){result.completeExceptionally(e);}
        return result;
    }
    static void connect(Context context,BluetoothDevice device) throws Exception {
        access(context,device,BluetoothProfile.A2DP,true);
        access(context,device,BluetoothProfile.HEADSET,true);
    }
    static boolean ready(Context context,BluetoothDevice device) throws Exception {
        return access(context,device,BluetoothProfile.A2DP,null)==BluetoothProfile.STATE_CONNECTED;
    }
    private static int access(Context context,BluetoothDevice device,int profile,Boolean connect) throws Exception {
        BluetoothAdapter adapter=BluetoothAdapter.getDefaultAdapter();
        CompletableFuture<Integer> result=new CompletableFuture<>();
        boolean accepted=adapter.getProfileProxy(context,new BluetoothProfile.ServiceListener(){
            @Override public void onServiceConnected(int id,BluetoothProfile proxy){
                try {
                    if(result.isCancelled())return;
                    int state=proxy.getConnectionState(device);
                    if(connect!=null){
                        if(connect&&state==BluetoothProfile.STATE_DISCONNECTED){
                            if(Boolean.FALSE.equals(Reflect.call(proxy,"connect",new Class[]{BluetoothDevice.class},device)))throw new IOException("系统拒绝接通音频");
                        }
                        if(connect&&id==BluetoothProfile.A2DP&&state==BluetoothProfile.STATE_CONNECTED)
                            Reflect.call(proxy,"setActiveDevice",new Class[]{BluetoothDevice.class},device);
                    }
                    int current=proxy.getConnectionState(device);
                    if(connect==null&&id==BluetoothProfile.A2DP&&current==BluetoothProfile.STATE_CONNECTED&&!device.equals(Reflect.call(proxy,"getActiveDevice",new Class[0])))current=BluetoothProfile.STATE_CONNECTING;
                    result.complete(current);
                }catch(Exception e){result.completeExceptionally(e);}
                finally{adapter.closeProfileProxy(id,proxy);}
            }
            @Override public void onServiceDisconnected(int id){result.completeExceptionally(new IOException("系统音频服务已断开"));}
        },profile);
        if(!accepted)throw new IOException("系统音频服务不可用");
        try{return result.get(3,TimeUnit.SECONDS);}
        catch(java.util.concurrent.TimeoutException e){result.cancel(false);throw new IOException("系统音频服务响应超时",e);}
    }
}
