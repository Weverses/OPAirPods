// SPDX-License-Identifier: GPL-3.0-or-later
package com.tlsu.pods;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import com.tlsu.pods.Routing.AudioSource;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

final class BluetoothBackend extends Binder {
    private static final long AUTOMATIC_SETTLE_MS = 500;
    private static final long PLAYBACK_DISCOVERY_MS = 4000;
    private static final long LINK_LOSS_SETTLE_MS = 750;
    private static final long OUTPUT_SELECT_MS = 12000;
    private static final String LAST_AIRPODS = "lastAirPodsAddress";
    final CaseBattery caseBattery = new CaseBattery();
    volatile CaseBatteryHooks.Publisher caseBatteryPublisher;
    private final CaseBatteryBleMonitor caseBatteryBle;
    final HeadMotion headMotion;
    private final HeadMotionStream motionStream;
    private final SpatialAudioController spatial;
    private final Map<String,Boolean> headMotionWear = new ConcurrentHashMap<>();
    private final ColorPodsModule module;
    private volatile Context context;
    private volatile Object manager;
    volatile boolean nativeLoaded;
    private final Object controlsLock = new Object(), commandLock = new Object();
    private final Object attConnectLock = new Object();
    private record Control(byte[] value, long received) {}
    private final Map<String, Map<Integer, Control>> states = new ConcurrentHashMap<>();
    private final Map<String, Map<Integer, ControlWrite>> controlWrites = new ConcurrentHashMap<>();
    private final Map<String,ControlWrite> controlRefreshes=new ConcurrentHashMap<>();
    private final Map<String,Control> eqReports=new ConcurrentHashMap<>();
    private final Map<String,ControlWrite> eqWrites=new ConcurrentHashMap<>();
    private record StemBinding(StemConfig config,BluetoothSocket socket,StemConfig.Dispatch dispatch,PlaybackSessions.Session<android.media.session.MediaController> playbackSession) {}
    private final Map<String,StemBinding> stemBindings=new ConcurrentHashMap<>();
    private final Map<String, AttChannel> channels = new ConcurrentHashMap<>();
    private final Map<String, java.util.List<Routing.Peer>> peerRecords=new ConcurrentHashMap<>();
    private final PlaybackSessions<android.media.session.MediaController> pausedSessions=new PlaybackSessions<>();
    private final Map<String,Map<String,Routing.PeerPlayback>> peerReports=new ConcurrentHashMap<>();
    private final Map<String,Claim> claims=new ConcurrentHashMap<>();
    private final java.util.Set<BluetoothSocket> validated=ConcurrentHashMap.newKeySet();
    // The OEM may finish connecting after our wait times out. Keep each
    // control-only intent until the corresponding reader starts.
    private final java.util.Set<String> controlOnlyConnects=ConcurrentHashMap.newKeySet();
    private final Map<String, AudioSource> audioSources = new ConcurrentHashMap<>();
    private final Map<String, Map<String,String>> peerTypes = new ConcurrentHashMap<>();
    private final Map<String,String> routeNotices = new ConcurrentHashMap<>();
    private final Map<String,HandoffNotice> handoffNotices=new ConcurrentHashMap<>();
    private final Map<String,ListeningModeNotice> modeNotices=new ConcurrentHashMap<>();
    private final Map<String,GameReturnState> gameReturns=new ConcurrentHashMap<>();
    private final Map<String,GameAutoplayGuard> gameAutoplay=new ConcurrentHashMap<>();
    private final java.util.Set<String> announced = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.ScheduledExecutorService routingWorker=java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"ColorPodsRouting");t.setDaemon(true);return t;});
    private final java.util.Set<String> requested = ConcurrentHashMap.newKeySet();
    private final HandoffState handoff=new HandoffState();
    private final Map<String,BluetoothSocket> sessions=new ConcurrentHashMap<>();
    private final Map<String,Integer> sessionCounts=new ConcurrentHashMap<>(),sessionDrops=new ConcurrentHashMap<>();
    private final java.util.concurrent.ExecutorService recoveryWorker=java.util.concurrent.Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"ColorPodsRecovery");t.setDaemon(true);return t;});
    private final java.util.concurrent.ExecutorService mediaRecoveryWorker=java.util.concurrent.Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"ColorPodsMediaRecovery");t.setDaemon(true);return t;});
    private final Map<String,Boolean> mediaReported=new ConcurrentHashMap<>();
    private final Map<String,HandoffState.Ticket> validationClaims=new ConcurrentHashMap<>();
    private final Map<String,Long> openedAt=new ConcurrentHashMap<>();
    private record PendingPlayback(BluetoothDevice device, MediaStartMonitor.Start start, long deadline) {}
    private PendingPlayback pendingPlayback;
    private volatile BluetoothDevice lastDevice;
    private long outputToken;
    private volatile CompletableFuture<Bundle> outputSelection;
    private MediaStartMonitor playbackMonitor;
    private volatile boolean gameWarning;
    private long sequence;

    BluetoothBackend(ColorPodsModule module) {
        this.module = module; attachInterface(null, BridgeClient.DESCRIPTOR);
        caseBatteryBle = new CaseBatteryBleMonitor(module, caseBattery, new CaseBatteryBleMonitor.Transport() {
            @Override public boolean current(BluetoothDevice device, BluetoothSocket socket) {
                return caseBatteryPublisher != null && sessions.get(device.getAddress()) == socket && socket.isConnected();
            }

            @Override public void request(BluetoothDevice device, BluetoothSocket socket, int mask) {
                onCaseWorker(device, socket, manager -> {
                    if (!caseBattery.needsBle(device.getAddress())) return;
                    OutputStream out = socket.getOutputStream();
                    synchronized (out) {
                        out.write(CaseBatteryBleCodec.requestKeys(mask));
                        out.flush();
                    }
                });
            }

            @Override public void publish(BluetoothDevice device, BluetoothSocket socket) {
                onCaseWorker(device, socket, manager -> caseBatteryPublisher.publish(manager, device));
            }

            @Override public void sample(BluetoothDevice device, BluetoothSocket socket,
                                         CaseBatteryBleCodec.Sample sample, long at) {
                synchronized (BluetoothBackend.this) {
                    if (current(device, socket)) caseBattery.updateBle(device.getAddress(), sample, at);
                }
            }
        });
        motionStream = new HeadMotionStream((address,connection,start,alternate) ->
                sendFrames(device(address), () -> sessions.get(address) == connection
                        && (!start || headMotionBlocked(address, connection) == null),
                        HeadMotionCodec.tracking(start, alternate)));
        HeadMotion.Transport transport = new HeadMotion.Transport() {
            public Iterable<String> addresses() { return java.util.List.copyOf(sessions.keySet()); }
            public Object connection(String address) { return sessions.get(address); }
            public String blocked(String address, Object connection) { return headMotionBlocked(address, connection); }
            public void send(String address, Object connection, boolean start, boolean alternate) throws Exception {
                motionStream.change(HeadMotionStream.Consumer.GESTURE, address, connection, start, alternate);
            }
        };
        headMotion = new HeadMotion(module,transport);
        spatial = new SpatialAudioController(module,transport,motionStream,headMotion.calls::busy,()->nativeLoaded);
    }
    private String headMotionBlocked(String address, Object connection) {
        if (connection == null || sessions.get(address) != connection
                || !((BluetoothSocket) connection).isConnected()) return "请先连接耳机";
        if (!Boolean.TRUE.equals(headMotionWear.get(address))) return "请佩戴耳机，等待佩戴状态更新";
        if (remoteCall(device(address))) return "另一台设备正在通话，暂不启用头部操控";
        if (handoff.claiming(address) || handoff.remoteOwns(address)) return "耳机正在其他设备使用，请先切回此手机";
        AudioSource source = audioSource(address);
        if (!source.recognized()) return "尚未确认耳机音频来源";
        if (source.type() != AudioSource.NONE) {
            try { if (!localAddress().equals(source.address())) return "耳机正在其他设备使用，请先切回此手机"; }
            catch (IOException e) { return "尚未确认耳机音频来源"; }
        }
        return null;
    }
    synchronized void attach(Context c) {
        if (context != null) return;
        context = c.getApplicationContext() == null ? c : c.getApplicationContext();
        caseBatteryBle.attach(context);
        headMotion.attach(context);
        try { spatial.attach(context); }
        catch (RuntimeException | LinkageError e) { module.error("Spatial audio monitor unavailable", e); }
        if (nativeLoaded) NativeBridge.setEnabled(context.getSharedPreferences("colorpods", 0).getBoolean("vendor", true));
        playbackMonitor=new MediaStartMonitor(context,module.getModuleApplicationInfo().uid,this::onLocalPlaybackStarted,this::publishMediaState,module::info);
    }
    private void publishMediaState(){
        spatial.changed();
        BluetoothDevice d=lastDevice;if(d!=null)publishMediaState(d);
    }
    private void publishMediaState(BluetoothDevice d){
        if(!multiActive())return;
        routingWorker.execute(()->{
            try{
                if(!multiActive()||handoff.claiming(d.getAddress()))return;
                String address=d.getAddress(),self=localAddress();
                BluetoothSocket expected=sessions.get(address);
                var records=peerRecords.getOrDefault(address,java.util.List.of());
                if(expected==null||!audioSource(address).recognized()||Routing.localRoleLost(self,records))return;
                boolean playing=reportLocalMedia(address,self);
                if(java.util.Objects.equals(mediaReported.get(address),playing))return;
                boolean sent=false;
                for(String peer:Routing.activePeers(self,records)){
                    sendFrames(d,()->canSendToPeer(address,self,peer,expected),Routing.streamingInfo(self,peer,playing));
                    sent=true;
                }
                if(sent&&sessions.get(address)==expected)mediaReported.put(address,playing);
            }catch(Exception e){routeFailure(d,e);}
        });
    }
    private boolean autoMedia(){return multiActive()&&context.getSharedPreferences("colorpods",0).getBoolean("autoMedia",true);}
    private boolean autoGameReturn(){return multiActive()&&context.getSharedPreferences("colorpods",0).getBoolean("autoGameReturn",false);}
    private GameReturnState gameState(BluetoothDevice device){return gameReturns.computeIfAbsent(device.getAddress(),k->new GameReturnState());}
    private GameAutoplayGuard gameGuard(BluetoothDevice device){return gameAutoplay.computeIfAbsent(device.getAddress(),k->new GameAutoplayGuard());}
    private GameReturnState.Target currentGame(){
        try{return GamePlayback.capture(context);}
        catch(Exception e){if(!gameWarning){gameWarning=true;module.error("Foreground game detection unavailable",e);}return null;}
    }
    private GameReturnState.Target currentForeground(){
        try{return GamePlayback.focusedIdentity(context);}
        catch(Exception e){if(!gameWarning){gameWarning=true;module.error("Foreground identity unavailable",e);}return null;}
    }
    private boolean audioActive(int uid){try{return GamePlayback.audible(context,uid);}catch(Exception e){return false;}}
    private boolean routeAudioActive(Claim claim){
        if(claim.game!=null)return claim.game.continues(currentGame());
        return claim.reconnect!=null?playbackStillActive(claim.reconnect):audioActive(claim.audioUid);
    }
    private boolean routeAudioValid(Claim claim){
        boolean audible=routeAudioActive(claim);
        if(claim.game==null)return audible;
        return claim.audioWindow.alive(audible||claim.game.sameApp(currentForeground()),audible,SystemClock.elapsedRealtime());
    }
    private boolean gameStillActive(GameReturnState state){
        GameReturnState.Target target=state.target();return target!=null&&target.continues(currentGame());
    }
    private void watchGameReturn(BluetoothDevice device,long id){
        GameReturnState state=gameState(device);if(!state.current(id))return;
        GameReturnState.Target active=currentGame(),target=state.target();boolean audible=target!=null&&target.continues(active);
        boolean focused=target!=null&&target.sameApp(active!=null?active:currentForeground());
        if(!autoGameReturn()||remoteCall(device)||!state.keepAudio(focused,audible,SystemClock.elapsedRealtime())){
            gameGuard(device).cancel();state.finish(id,false);module.info("Game return cancelled: game left foreground, audio ended, screen locked, or feature/call changed");return;
        }
        gameGuard(device).arm(state.target(),SystemClock.elapsedRealtime());
        if(audible&&state.due(id,SystemClock.elapsedRealtime())&&!handoff.claiming(device.getAddress())
                &&handoff.remoteOwns(device.getAddress())&&canAutomaticallySwitch(device,true)){
            String peer=state.peer();
            if(state.begin(id,SystemClock.elapsedRealtime())){
                Bundle request=BridgeClient.forDevice(device.getAddress());request.putBoolean("automatic",true);
                request.putBoolean("gameReturn",true);request.putLong("gameReturnId",id);request.putString("target",peer);
                module.info("Game return: remote paused; requesting route without media commands");
                queueRoute(device,request,null).whenComplete((result,error)->{
                    state.finish(id,error==null);module.info("Game return finished: "+(error==null?"confirmed":error.getMessage()));
                });
            }
        }
        if(state.current(id))routingWorker.schedule(()->watchGameReturn(device,id),500,java.util.concurrent.TimeUnit.MILLISECONDS);
    }
    private boolean remoteCall(BluetoothDevice device){
        String address=device.getAddress();
        AudioSource source = audioSource(address);
        try{if(source.type()==AudioSource.CALL&&!localAddress().equals(source.address()))return true;}catch(IOException ignored){}
        return peerReports.getOrDefault(address,Map.of()).values().stream().anyMatch(report->report.message().call());
    }
    private AudioSource audioSource(String address) {
        return audioSources.getOrDefault(address, AudioSource.UNREPORTED);
    }
    private boolean canAutomaticallySwitch(BluetoothDevice device,boolean returningToGame){
        String address=device.getAddress();
        try{return canAutomaticallySwitch(address,localAddress(),sessions.get(address),returningToGame);}
        catch(IOException ignored){return false;}
    }
    private boolean canAutomaticallySwitch(String address,String self,BluetoothSocket expected,boolean returningToGame){
        synchronized(controlsLock){
            return expected!=null&&sessions.get(address)==expected&&expected.isConnected()
                    &&Routing.canAutomaticallySwitch(self,audioSource(address),peerRecords.get(address),
                    peerReports.getOrDefault(address,Map.of()),returningToGame);
        }
    }
    private boolean reportLocalMedia(String address,String self){
        if(!MediaPlayback.playing(context))return false;
        synchronized(controlsLock){
            AudioSource source = audioSource(address);
            return !handoff.claiming(address)&&!handoff.remoteOwns(address)
                    &&source.type()==AudioSource.MEDIA&&self.equals(source.address());
        }
    }
    private boolean needsReclaim(BluetoothDevice d){
        String address=d.getAddress();
        if(handoff.claiming(address)){HandoffState.Ticket validation=validationClaims.get(address);return validation!=null&&handoff.claiming(validation);}
        try{
            socket(d);String self=localAddress();
            synchronized(controlsLock){
                AudioSource source = audioSource(address);
                return source.recognized() && Routing.needsReclaim(self,source.address(),source.type(),
                        handoff.remoteOwns(address),peerRecords.getOrDefault(address,java.util.List.of()));
            }
        }catch(Exception e){return true;}
    }
    private void onLocalPlaybackStarted(MediaStartMonitor.Start start){
        if(!autoMedia())return;
        BluetoothDevice d=recentAirPods();
        if(d==null)return;
        long deadline=SystemClock.elapsedRealtime()+PLAYBACK_DISCOVERY_MS;
        routingWorker.execute(()->{
            if(!d.equals(lastDevice)||!autoMedia()||claims.containsKey(d.getAddress()))return;
            PendingPlayback previous = pendingPlayback;
            boolean samePlayback = previous != null && previous.device().equals(d)
                    && start.uid() >= 0 && previous.start().uid() == start.uid()
                    && playbackStillActive(previous.start());
            if (samePlayback && previous.start().player() != null && start.player() == null) return;
            var pending=new PendingPlayback(d,start,samePlayback ? previous.deadline() : deadline);
            pendingPlayback=pending;
            tryPlaybackStart(pending);
        });
    }
    private void tryPlaybackStart(PendingPlayback pending){
        if(pendingPlayback!=pending)return;
        BluetoothDevice d=pending.device();
        MediaStartMonitor.Start start=pending.start();
        if(!d.equals(lastDevice)||!autoMedia()||claims.containsKey(d.getAddress())||outputPending()||!playbackStillActive(start)){
            pendingPlayback=null;
            return;
        }
        if(SystemClock.elapsedRealtime()>=pending.deadline()){
            pendingPlayback=null;
            module.info("Automatic AirPods switch skipped: idle source unconfirmed");
            return;
        }
        BluetoothSocket control = sessions.get(d.getAddress());
        boolean reconnect = (control == null || !control.isConnected()) && Boolean.FALSE.equals(aclConnected(d))
                && canConnectControl(d) && AudioLinks.usingBuiltInOutput(context);
        if(!reconnect&&!canAutomaticallySwitch(d,false)){
            routingWorker.schedule(()->tryPlaybackStart(pending),250,java.util.concurrent.TimeUnit.MILLISECONDS);
            return;
        }
        pendingPlayback=null;
        boolean gameSource;GameReturnState.Target game;
        try{
            gameSource=GamePlayback.gameSource(context,start.uid(),start.gameUsage());
            game=gameSource?GamePlayback.fromStart(context,start):null;
        }catch(Exception e){module.info("Playback intent deferred: source identity unavailable");return;}
        PlaybackStartPolicy.Mode mode=PlaybackStartPolicy.classify(start.player()!=null,gameSource,game!=null,!start.players().isEmpty()||game!=null);
        if(mode==PlaybackStartPolicy.Mode.IGNORE){module.info("Playback intent ignored: uid="+start.uid()+" gameSource="+gameSource);return;}
        GameReturnState loan=gameState(d);
        if(game!=null){
            if(loan.localMedia()&&!handoff.remoteOwns(d.getAddress())&&!handoff.claiming(d.getAddress()))return;
            GameReturnState.Target borrowed=loan.target();
            if(borrowed!=null&&borrowed.continues(game)){
                return;
            }
        }
        if(!reconnect&&!needsReclaim(d))return;
        Bundle intent=BridgeClient.forDevice(d.getAddress());intent.putBoolean("automatic",true);
        if(start.player()==null){intent.putBoolean("audioOnly",true);intent.putInt("audioUid",start.uid());}
        module.info("Playback intent: uid="+start.uid()+" mode="+mode);
        if(reconnect)module.info("Playback started while AirPods were disconnected; reconnecting for media");
        queueRoute(d,intent,start.player(),game,reconnect?start:null).whenComplete((result,error)->{
            if(error!=null)module.info("Automatic takeover ended: "+error.getMessage());
        });
    }
    private synchronized BluetoothDevice recentAirPods() {
        if (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            return null;
        if (lastDevice != null && lastDevice.getBondState() == BluetoothDevice.BOND_BONDED) return lastDevice;
        String address = context.getSharedPreferences("colorpods", 0).getString(LAST_AIRPODS, null);
        if (BluetoothAdapter.checkBluetoothAddress(address)) {
            BluetoothDevice saved = device(address);
            if (saved.getBondState() == BluetoothDevice.BOND_BONDED && (AudioLinks.pairedAirPods(saved) || isAirPods(saved))) {
                lastDevice = saved;
                return saved;
            }
        }
        // The first run after an upgrade may only have the system's pairing history.
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled()) return null;
        try {
            Object history = Reflect.call(adapter, "getMostRecentlyConnectedDevices", new Class<?>[0]);
            if (history instanceof List<?> devices) for (Object entry : devices) {
                if (entry instanceof BluetoothDevice recent && AudioLinks.pairedAirPods(recent)) {
                    lastDevice = recent;
                    return recent;
                }
            }
        } catch (ReflectiveOperationException ignored) {}
        return null;
    }
    private boolean playbackStillActive(MediaStartMonitor.Start start){
        if(start.player()==null)return audioActive(start.uid());
        var state=start.player().getPlaybackState();
        return MediaPlayback.local(start.player())&&state!=null&&state.getState()==android.media.session.PlaybackState.STATE_PLAYING;
    }
    void manager(Object value) throws ReflectiveOperationException {
        manager = value;
        if (context == null) attach((Context) airPodsField(value, HostTargets.EXT_MANAGER_CONTEXT));
        module.info("Captured OEM AirPodsManager");
    }
    boolean isAirPods(BluetoothDevice device){
        Object current=manager;
        if(device==null||current==null)return false;
        if(sessions.containsKey(device.getAddress()))return true;
        try{return Boolean.TRUE.equals(airPodsMethod(current,HostTargets.EXT_MANAGER_IDENTIFY).invoke(current,device));}
        catch(Exception ignored){return false;}
    }
    private static java.lang.reflect.Method airPodsMethod(Object manager, String key) throws NoSuchMethodException {
        var method = HostTargets.methodOrNull(key, manager.getClass().getClassLoader());
        if (method == null) throw new NoSuchMethodException(key);
        return method;
    }
    private static Object airPodsField(Object manager, String key) throws ReflectiveOperationException {
        var field = HostTargets.fieldOrNull(key, manager.getClass().getClassLoader());
        if (field == null) throw new NoSuchFieldException(key);
        return field.get(manager);
    }
    synchronized boolean recordNativeCaseBattery(BluetoothDevice device, BluetoothSocket reader,
                                                  boolean isMax, int[] raw) {
        String address = device.getAddress();
        if (reader != null && sessions.get(address) != reader) return false;
        caseBattery.update(address, isMax, raw, SystemClock.elapsedRealtime());
        return true;
    }
    synchronized void packet(byte[] bytes, int length, BluetoothDevice device,BluetoothSocket reader) {
        if (device == null || !Routing.header(bytes, length)) return;
        String address = device.getAddress();
        BluetoothSocket observed = sessions.get(address);
        if (reader != null) {
            if (observed != reader) return;
        } else {
            // Hooks can attach after an OEM reader has already started.
            try {
                BluetoothSocket current = socket(device);
                if (observed != current) sessionOpened(device, current);
                observed = current;
            } catch (Exception ignored) {
                return;
            }
        }
        // Serialize synchronous packet state with session replacement.
        BluetoothSocket packetSession = observed;
        if (bytes[4] == 0x31) {
            CaseBatteryBleCodec.Keys keys = CaseBatteryBleCodec.keys(bytes, length);
            if (keys != null) caseBatteryBle.keys(device.getAddress(), packetSession, keys);
            return;
        }
        Boolean worn = HeadMotionCodec.worn(bytes, length);
        if (worn != null) {
            Boolean old=headMotionWear.put(device.getAddress(), worn); headMotion.changed();
            if (!worn.equals(old)) spatial.changed();
        }
        if (HeadMotionCodec.header(bytes, length, 0x17)) {
            spatial.packet(address,reader,bytes,length,SystemClock.elapsedRealtimeNanos());
            headMotion.packet(device.getAddress(), packetSession, bytes, length); return;
        }
        if(bytes[4]==0x63){
            try{
                CustomEq eq=CustomEq.parse(bytes,length);
                synchronized(controlsLock){eqReports.put(address,new Control(eq.value(),++sequence));}
            }catch(IllegalArgumentException ignored){}
            return;
        }
        if (bytes[4] == 0x2e) {
            try {
                var records=Routing.peerRecords(bytes,length);
                java.util.List<Routing.Peer> previous;
                synchronized(controlsLock){
                    previous=peerRecords.put(address,records);
                    Map<String,Routing.PeerPlayback> reports=peerReports.get(address);
                    if(reports!=null)reports.keySet().removeIf(sender->records.stream().noneMatch(peer->peer.active()&&peer.address().equals(sender)));
                }
                if(!records.equals(previous))try{String self=localAddress();module.info("TiPi peers: "+records.stream().map(p->(self.equals(p.address())?"self":"peer")+"/role="+Integer.toHexString(p.role())+"/state="+Integer.toHexString(p.state())).collect(java.util.stream.Collectors.toList()));}catch(IOException ignored){}
                announce(device);
                observeHandoffOwner(device,records);
                BluetoothSocket active=sessions.get(device.getAddress());if(active!=null&&!validated.contains(active))routingWorker.execute(()->validateSession(device,active)); } catch (IllegalArgumentException ignored) {}
        }
        if (bytes[4] == 0x0e && length >= 13) {
            String source=Routing.mac(bytes,6,true);
            int sourceType=bytes[12]&255;
            AudioSource previous, current;
            synchronized(controlsLock){
                current = new AudioSource(source, sourceType, ++sequence);
                previous = audioSources.put(address, current);
            }
            boolean changed = previous == null || previous.type() != sourceType || !source.equals(previous.address());
            if (changed) headMotion.changed();
            spatial.changed();
            routingWorker.execute(() -> updateStemForSource(device, packetSession));
            if (!current.recognized()) {
                if (previous == null || previous.type() != sourceType)
                    module.info("Unrecognized AirPods audio source type: " + sourceType);
                return;
            }
            if(changed)try{module.info("Audio source: local="+localAddress().equals(source)+" type="+sourceType);}catch(IOException ignored){}

            if(multiActive())try{
                String self=localAddress();long at=SystemClock.elapsedRealtime();
                boolean local=self.equals(source);
                yieldAudio(device,handoff.source(address,local,sourceType),"音频来源已切换到另一台设备");
                if(changed)publishMediaState(device);
                boolean localIdle=sourceType==0&&!handoff.remoteOwns(address)&&!handoff.claiming(address)
                        &&Routing.locallySelected(self,source,sourceType,peerRecords.getOrDefault(address,java.util.List.of()));
                HandoffNotice.Event notice=handoffNotices.computeIfAbsent(device.getAddress(),k->new HandoffNotice())
                    .observe(self,source,sourceType,at);
                queueHandoffNotice(device,notice);
                routingWorker.execute(()->{
                    if(sessions.get(address)!=packetSession)return;
                    GameReturnState state=gameState(device);
                    state.source(self,source,sourceType,at);
                    if(localIdle)state.selectedLocalIdle();
                });
            }catch(IOException e){routeFailure(device,e);}
        }
        if(bytes[4]==0x11)try{
            Routing.Message message=Routing.response(bytes,length);
            Routing.PeerPlayback previous;
            synchronized(controlsLock){
                var records=peerRecords.get(address);
                boolean currentPeer=records==null||records.stream().anyMatch(peer->peer.active()&&peer.address().equals(message.sender()));
                AudioSource audio = audioSource(address);
                previous=message.decisive()&&(currentPeer||audio.recognized()&&message.sender().equals(audio.address()))
                        ?peerReports.computeIfAbsent(address,k->new ConcurrentHashMap<>()).put(message.sender(),new Routing.PeerPlayback(message,++sequence)):null;
            }
            if(message.kind()!=null)peerTypes.computeIfAbsent(device.getAddress(),k->new ConcurrentHashMap<>()).put(message.sender(),message.kind());
            if(multiActive()){
                String self=localAddress();long now=SystemClock.elapsedRealtime();
                if(!canSendToPeer(address,self,message.sender(),packetSession))return;
                HandoffNotice notice=handoffNotices.computeIfAbsent(device.getAddress(),k->new HandoffNotice());
                if(message.relinquish()){
                    yieldAudio(device,handoff.requestRemote(device.getAddress()),message.reversed()?"另一台设备已撤销切换，可手动切回手机":"音频已交给另一台设备，控制连接保留");
                    queueHandoffNotice(device,notice.requestRemote(self,message.sender(),now));
                }
                if(message.decisive()&&!handoff.claiming(device.getAddress()))
                    queueHandoffNotice(device,notice.observePlayback(self,message.sender(),Boolean.TRUE.equals(message.playing()),now));
                routingWorker.execute(()->{
                    if(sessions.get(address)!=packetSession)return;
                    GameReturnState state=gameState(device);
                    if(message.relinquish())state.remoteRequest(message.sender());
                    state.playback(message.sender(),message.decisive()?message.playing():null,message.call(),now);
                    if(autoGameReturn()&&message.playing()!=null&&(previous==null||!java.util.Objects.equals(previous.message().playing(),message.playing())))module.info("Game return peer playback: playing="+message.playing()+" category="+message.category());
                });
            }
        }catch(IllegalArgumentException|IOException ignored){}
        if (!Protocol.isControl(bytes, length)) return;
        int command = bytes[6] & 255;
        if(command==0x0d){
            ListeningModeNotice.Event event=modeNotices.computeIfAbsent(device.getAddress(),k->new ListeningModeNotice())
                .observe(bytes[7]&255,SystemClock.elapsedRealtime());
            if(event!=null){
                module.info("Listening mode change confirmed: id="+event.id()+" mode="+event.mode());
                routingWorker.execute(()->publishModeNotice(device,event));
            }
            return;
        }
        if (!Protocol.COMMANDS.containsKey(command)&&command!=6&&command!=0x39) return;
        if(command==0x17)module.info("AACP press-speed state received: "+Protocol.hex(bytes,7,11));
        synchronized (controlsLock) {
            states.computeIfAbsent(address, k -> new ConcurrentHashMap<>())
                .put(command, new Control(Arrays.copyOfRange(bytes, 7, 11), ++sequence));
        }
        if(command==0x39){StemBinding binding=stemBindings.get(device.getAddress());int mask=bytes[7]&255;
            if(binding!=null&&binding.socket==packetSession&&mask<=15)binding.dispatch.report(mask);}
        if(command==6){
            int value=bytes[7]&255;module.info("AACP ownership received: "+value);
            HandoffState.Ticket ticket=handoff.ownership(device.getAddress(),value);
            if(multiActive()){
                yieldAudio(device,ticket,"耳机所有权已交给另一台设备");
                if(ticket!=null)try{
                    queueHandoffNotice(device,handoffNotices.computeIfAbsent(device.getAddress(),k->new HandoffNotice())
                            .requestRemote(localAddress(),null,SystemClock.elapsedRealtime()));
                    requestState(device,100);
                }catch(IOException ignored){}
            }
        }
    }
    private void updateStemForSource(BluetoothDevice device, BluetoothSocket expected) {
        if (sessions.get(device.getAddress()) != expected) return;
        if (stemRouteLocal(device)) restoreStem(device, expected);
        else try { suspendStem(device); }
        catch (Exception e) { module.info("Stem route suspension unavailable: " + e.getMessage()); }
    }
    private void observeHandoffOwner(BluetoothDevice device,java.util.List<Routing.Peer> records){
        String address=device.getAddress();
        if(!multiActive()||handoff.claiming(address))return;
        try{
            String self=localAddress(),owner=Routing.selectedHost(records);
            queueHandoffNotice(device,handoffNotices.computeIfAbsent(address,k->new HandoffNotice())
                    .observeOwner(self,owner,SystemClock.elapsedRealtime()));
            BluetoothSocket expected=sessions.get(address);
            if(self.equals(owner)&&expected!=null&&!handoff.remoteOwns(address))routingWorker.execute(()->{
                if(sessions.get(address)==expected)gameState(device).selectedLocalIdle();
            });
        }catch(IOException ignored){}
    }
    private void queueHandoffNotice(BluetoothDevice device,HandoffNotice.Event event){
        if(event==null)return;
        module.info("Handoff notice confirmed: id="+event.id()+" type="+event.type());
        routingWorker.schedule(()->publishHandoffNotice(device,event),event.remote()?600:0,java.util.concurrent.TimeUnit.MILLISECONDS);
    }
    private void publishHandoffNotice(BluetoothDevice device,HandoffNotice.Event event){
        HandoffNotice state=handoffNotices.get(device.getAddress());
        if(!multiActive()||state==null||state.pending(event.id(),SystemClock.elapsedRealtime())==null)return;
        try{
            // Existing protected host receiver wakes the cards process even
            // when no settings page is open. Payload is read back over Binder.
            android.content.Intent intent=new android.content.Intent(HostHandoffCapsule.ACTION)
                .setClassName("com.heytap.mydevices",HostHandoffCapsule.RECEIVER)
                .putExtra("address",device.getAddress()).putExtra("noticeId",event.id());
            context.sendBroadcast(intent);
            module.info("Handoff capsule event dispatched: id="+event.id()+" remote="+event.remote());
        }catch(Exception e){module.error("Handoff capsule dispatch failed",e);}
        routingWorker.schedule(()->publishHandoffNotice(device,event),HandoffNotice.RETRY_MS,java.util.concurrent.TimeUnit.MILLISECONDS);
    }
    private void publishModeNotice(BluetoothDevice device,ListeningModeNotice.Event event){
        ListeningModeNotice state=modeNotices.get(device.getAddress());
        if(state==null||state.pending(event.id(),SystemClock.elapsedRealtime())==null)return;
        try{
            context.sendBroadcast(new android.content.Intent(HostHandoffCapsule.MODE_ACTION)
                .setClassName("com.heytap.mydevices",HostHandoffCapsule.RECEIVER)
                .putExtra("address",device.getAddress()).putExtra("noticeId",event.id()));
        }catch(Exception e){module.error("Listening mode capsule dispatch failed",e);}
        routingWorker.schedule(()->publishModeNotice(device,event),HandoffNotice.RETRY_MS,java.util.concurrent.TimeUnit.MILLISECONDS);
    }
    synchronized void sessionOpened(BluetoothDevice device,BluetoothSocket socket){
        String address = device.getAddress();
        BluetoothSocket previous = sessions.get(address);
        if (previous == socket) return;
        if (previous != null) clearSession(device);
        sessions.put(address, socket);
        HandoffNotice notice=handoffNotices.get(address);
        if(notice!=null)notice.reconnected();
        lastDevice = device;
        if (context != null) {
            var preferences = context.getSharedPreferences("colorpods", 0);
            if (!address.equals(preferences.getString(LAST_AIRPODS, null)))
                preferences.edit().putString(LAST_AIRPODS, address).apply();
        }
        openedAt.put(address, SystemClock.elapsedRealtime());
        sessionCounts.merge(address, 1, Integer::sum);
        module.info("OEM AACP session opened");
        if (controlOnlyConnects.remove(address)) {
            validated.add(socket);
            module.info("Control-only AACP session opened");
        }
        caseBatteryBle.opened(device, socket);
        spatial.changed();
        requestState(device,1000);
        new Handler(Looper.getMainLooper()).postDelayed(()->routingWorker.execute(()->restoreStem(device,socket)),1500);
        new Handler(Looper.getMainLooper()).postDelayed(()->routingWorker.execute(()->validateSession(device,socket)),5000);
    }
    private boolean peerTakingOver(String address,String self){for(Routing.Peer peer:peerRecords.getOrDefault(address,java.util.List.of()))if(!peer.address().equals(self)&&peer.takingOver())return true;return false;}
    private void validateSession(BluetoothDevice device,BluetoothSocket expected){
        String address=device.getAddress();
        try{
            if(!multiActive()||sessions.get(address)!=expected||validated.contains(expected)||handoff.claiming(address)||SystemClock.elapsedRealtime()<openedAt.getOrDefault(address,0L)+5000)return;
            String self=localAddress();
            if(gameState(device).pending()){validated.add(expected);module.info("Passive AACP restore: foreground game loan retained");return;}
            AudioSource source = audioSource(address);
            if(!source.recognized())return;
            if(handoff.remoteOwns(address)||source.type()!=AudioSource.NONE&&!self.equals(source.address())){validated.add(expected);module.info("Passive AACP restore: remote route retained");return;}
            // Opening a control channel is not a playback intent. With another
            // host present, keep its/current idle selection until a real request.
            var currentPeers=peerRecords.get(address);
            if(currentPeers==null)return;
            if(currentPeers.stream().anyMatch(p->!p.address().equals(self))){validated.add(expected);module.info("Passive AACP restore: multi-device selection retained");return;}
            if(!canAutomaticallySwitch(address,self,expected,false))return;
            validated.add(expected);HandoffState.Ticket validation=handoff.beginClaim(address);validationClaims.put(address,validation);
            sendFrames(device,()->multiActive()&&handoff.claiming(validation)&&canAutomaticallySwitch(address,self,expected,false)
                    &&peerRecords.getOrDefault(address,List.of()).stream().allMatch(peer->self.equals(peer.address())),()->handoff.arm(validation),Routing.ownership(true));requestState(device,500);
            module.info("Initial AACP validation claim sent");
            new Handler(Looper.getMainLooper()).postDelayed(()->routingWorker.execute(()->{
                try{
                    if(sessions.get(address)!=expected||!multiActive()||!handoff.claiming(validation)){validationClaims.remove(address,validation);return;}
                    validationClaims.remove(address,validation);
                    AudioSource observed = audioSource(address);
                    if (!observed.recognized()) { handoff.cancel(validation); return; }
                    boolean localAudio=self.equals(observed.address())&&observed.type()!=AudioSource.NONE;
                    module.info("Validation settled: localSource="+localAudio+" localPlayback="+MediaPlayback.playing(context)+" peerCount="+peerRecords.getOrDefault(address,List.of()).size());
                    if(!localAudio&&observed.type()!=AudioSource.NONE){
                        yieldAudio(device,handoff.requestRemote(address),"音频来源已切换到另一台设备");
                    }else{
                        handoff.finishClaim(validation,true);
                        module.info("Validation complete; current ownership retained while idle");
                    }
                }catch(Exception e){handoff.finishClaim(validation,false);routeFailure(device,e);}
            }),3000);
        }catch(Exception e){HandoffState.Ticket validation=validationClaims.remove(address);if(validation!=null)handoff.finishClaim(validation,false);routeFailure(device,e);}
    }
    synchronized void sessionClosed(BluetoothDevice device,BluetoothSocket socket){
        if(sessions.get(device.getAddress())!=socket)return;
        module.info("OEM AACP reader ended; clearing stale device state");
        endControlSession(device);
        recoverControl(device);
    }
    BluetoothSocket observedSocket(BluetoothDevice device) {
        return device == null ? null : sessions.get(device.getAddress());
    }
    synchronized void controlClosed(BluetoothDevice device, BluetoothSocket expected) {
        if (expected != null && observedSocket(device) == expected && !expected.isConnected()) endControlSession(device);
    }
    private void endControlSession(BluetoothDevice device) {
        String address = device.getAddress();
        AudioSource previous = audioSource(address);
        int generation = sessionCounts.getOrDefault(address, 0);
        clearSession(device);
        if (!multiActive() || !previous.reported() || !previous.recognized() || previous.type() == AudioSource.NONE) return;
        try {
            if (!localAddress().equals(previous.address())) return;
            routingWorker.schedule(() -> confirmLinkLoss(device, generation), LINK_LOSS_SETTLE_MS,
                    java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (IOException ignored) {}
    }
    private synchronized void confirmLinkLoss(BluetoothDevice device, int generation) {
        String address = device.getAddress();
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (!multiActive() || sessions.containsKey(address) || sessionCounts.getOrDefault(address, 0) != generation
                || adapter == null || !adapter.isEnabled() || !Boolean.FALSE.equals(aclConnected(device))) return;
        HandoffNotice notice = handoffNotices.computeIfAbsent(address, key -> new HandoffNotice());
        queueHandoffNotice(device, notice.linkLost(SystemClock.elapsedRealtime()));
    }
    boolean suppressGamePlay(String address,int key,boolean pressed){
        // AVRCP PLAY (0x44), not pause, volume or any app's own play controls.
        if(key!=0x44||address==null)return false;
        GameAutoplayGuard guard=gameAutoplay.get(address.toUpperCase(java.util.Locale.ROOT));if(guard==null)return false;
        boolean enabled=autoGameReturn();if(!enabled)guard.cancel();
        boolean block=guard.blockPlay(pressed,SystemClock.elapsedRealtime(),enabled?currentForeground():null);
        if(block)module.info("Suppressed AVRCP PLAY during foreground game handoff: pressed="+pressed);
        return block;
    }
    boolean suppressAutomaticPlay(){
        if(!multiActive())return false;
        for(String address:sessions.keySet())if(handoff.remoteOwns(address))return true;
        if(autoGameReturn()){GameReturnState.Target game=currentForeground();long now=SystemClock.elapsedRealtime();
            for(GameAutoplayGuard guard:gameAutoplay.values())if(guard.protects(now,game))return true;}
        return false;
    }
    private void yieldAudio(BluetoothDevice device,HandoffState.Ticket ticket,String notice){
        yieldAudio(device,ticket,notice,true);
    }
    private void yieldAudio(BluetoothDevice device,HandoffState.Ticket ticket,String notice,boolean pauseMedia){
        if(ticket==null||!multiActive())return;
        var playbackSession=pausedSessions.capture(device.getAddress());
        java.util.function.BooleanSupplier valid=()->multiActive()&&handoff.current(ticket)&&pausedSessions.current(playbackSession);
        routingWorker.execute(()->{
            try{
                if(!valid.getAsBoolean())return;
                String address=device.getAddress(),self=localAddress();
                BluetoothSocket expected=sessions.get(address);
                java.util.function.BooleanSupplier canYield=()->valid.getAsBoolean()&&expected!=null
                        &&sessions.get(address)==expected&&!Routing.localRoleLost(self,peerRecords.getOrDefault(address,java.util.List.of()));
                if(!canYield.getAsBoolean())return;
                if(pauseMedia){
                    if(autoGameReturn()){
                        long id=gameState(device).capture(currentGame());
                        if(id!=0){GameReturnState.Target target=gameState(device).target();
                            gameGuard(device).arm(target,SystemClock.elapsedRealtime());module.info("Game return armed for foreground game");
                            routingWorker.schedule(()->watchGameReturn(device,id),500,java.util.concurrent.TimeUnit.MILLISECONDS);}
                    }
                    var paused=pausedSessions.pause(playbackSession,()->canYield.getAsBoolean()?MediaPlayback.pause(context,null):java.util.List.of());
                    if(!paused.isEmpty())module.info("Remote handoff: paused "+paused.get(0).getPackageName());
                }
                try{suspendStem(device);}catch(Exception e){module.info("Stem handoff suspension unavailable: "+e.getMessage());}
                sendFrames(device,canYield,Routing.ownership(false));
                for(String peer:Routing.activePeers(self,peerRecords.getOrDefault(address,java.util.List.of())))
                    sendFrames(device,()->canYield.getAsBoolean()&&canSendToPeer(address,self,peer,expected),Routing.streamingInfo(self,peer,false));
                if(!canYield.getAsBoolean())return;
                mediaReported.put(device.getAddress(),false);
                // Upstream disconnects A2DP/HFP here. In the native ColorOS
                // integration that makes Settings report the earbuds disconnected.
                // PAUSE suspends the media stream; keep profiles and AACP alive.
                routeNotices.put(device.getAddress(),notice);
                module.info("Remote handoff: ownership yielded; audio profiles and AACP retained");
            }catch(Exception e){if(valid.getAsBoolean())routeFailure(device,e);}
        });
    }
    private Boolean aclConnected(BluetoothDevice device){
        try{return (Boolean)Reflect.call(device,"isConnected",new Class[0]);}
        catch(Exception ignored){return null;}
    }
    private void requireControlLink(BluetoothDevice device,boolean activeRequest)throws IOException{
        if(!ConnectionState.canRecoverControl(activeRequest,activeRequest?null:aclConnected(device)))
            throw new IOException("耳机没有已确认的蓝牙连接，已停止后台恢复");
    }
    private boolean canConnectControl(BluetoothDevice device) {
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        Context c = context;
        return manager != null && adapter != null && adapter.isEnabled() && c != null
                && c.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == android.content.pm.PackageManager.PERMISSION_GRANTED
                && device.getBondState() == BluetoothDevice.BOND_BONDED;
    }
    private synchronized boolean prepareControlConnect(BluetoothDevice device, boolean controlOnly) {
        try { socket(device); return false; }
        catch (Exception ignored) {
            if (controlOnly) controlOnlyConnects.add(device.getAddress());
            return true;
        }
    }
    private void ensureControl(BluetoothDevice device,java.util.function.BooleanSupplier valid,long timeout,
                               boolean activeRequest, boolean controlOnly)throws Exception{
        if(!valid.getAsBoolean())throw new IOException("控制恢复已取消");
        try{socket(device);return;}catch(Exception ignored){}
        if(context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)!=android.content.pm.PackageManager.PERMISSION_GRANTED)throw new IOException("系统蓝牙连接权限不可用");
        if(!canConnectControl(device))throw new IOException("请先开启蓝牙并完成耳机配对");
        if(!valid.getAsBoolean())throw new IOException("控制恢复已取消");
        requireControlLink(device,activeRequest);
        if(!prepareControlConnect(device,controlOnly))return;
        if (controlOnly) module.info("Requesting OEM AACP control-only connection");
        Object current = manager;
        airPodsMethod(current, HostTargets.EXT_MANAGER_RECONNECT).invoke(current, device);
        long until=SystemClock.elapsedRealtime()+timeout;
        while(SystemClock.elapsedRealtime()<until){if(!valid.getAsBoolean())throw new IOException("控制恢复已取消");requireControlLink(device,activeRequest);try{socket(device);return;}catch(Exception ignored){}SystemClock.sleep(100);}
        throw new IOException("原生控制通道重连超时，请检查耳机是否可用后重试");
    }
    private void recoverControl(BluetoothDevice device){
        if(context==null||context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT)!=android.content.pm.PackageManager.PERMISSION_GRANTED)return;
        if(!multiActive()||!BluetoothAdapter.getDefaultAdapter().isEnabled()||device.getBondState()!=BluetoothDevice.BOND_BONDED||!Boolean.TRUE.equals(aclConnected(device)))return;
        var playbackSession=pausedSessions.capture(device.getAddress());
        HandoffState.Ticket ticket=handoff.recoveryTicket(device.getAddress());if(ticket==null)return;
        java.util.function.BooleanSupplier valid=()->multiActive()&&handoff.current(ticket)&&pausedSessions.current(playbackSession);
        int attempt=handoff.recovery(device.getAddress());if(attempt==0)return;
        new Handler(Looper.getMainLooper()).postDelayed(()->recoveryWorker.execute(()->{
            try{
                if(!valid.getAsBoolean()||!Boolean.TRUE.equals(aclConnected(device)))return;
                ensureControl(device,valid,5500,false,true);
                if(!valid.getAsBoolean()||!Boolean.TRUE.equals(aclConnected(device)))return;
                routeNotices.put(device.getAddress(),"控制通道已恢复，音频仍由另一台设备使用");
                module.info("Recovered OEM AACP after remote handoff; audio not reconnected");
            }catch(Exception e){if(!valid.getAsBoolean()||!Boolean.TRUE.equals(aclConnected(device)))return;routeFailure(device,e);recoverControl(device);}
        }),attempt*1000L);
    }
    private void clearSession(BluetoothDevice device) {
        String address = device.getAddress();
        BluetoothSocket ended = sessions.remove(address);
        if (ended != null) {
            validated.remove(ended);
            sessionDrops.merge(address, 1, Integer::sum);
            routingWorker.execute(() -> motionStream.forget(address, ended));
        }
        handoff.disconnected(address);
        headMotionWear.remove(address);
        headMotion.disconnected(address);
        caseBattery.disconnected(address);
        caseBatteryBle.closed(address);
        pausedSessions.disconnected(address);
        stemBindings.remove(address);
        GameReturnState game=gameState(device);boolean retain=false;
        if(autoGameReturn()&&game.pending())try{
            retain=game.target().sameApp(currentForeground())&&Boolean.TRUE.equals(Reflect.call(device,"isConnected",new Class[0]));
        }catch(Exception ignored){}
        spatial.changed();
        synchronized(controlsLock){
            states.remove(address);controlWrites.remove(address);controlRefreshes.remove(address);eqReports.remove(address);eqWrites.remove(address);
            peerReports.remove(address);peerRecords.remove(address);audioSources.remove(address);
        }
        requested.remove(device.getAddress());
        validationClaims.remove(device.getAddress());mediaReported.remove(device.getAddress());openedAt.remove(device.getAddress());
        HandoffNotice notice=handoffNotices.get(address);
        if(notice!=null)notice.disconnected(peerTypes.getOrDefault(address,Map.of()),SystemClock.elapsedRealtime());
        peerTypes.remove(address);routeNotices.remove(address);announced.removeIf(key->key.startsWith(address+"/"));
        ListeningModeNotice modeNotice=modeNotices.get(device.getAddress());if(modeNotice!=null)modeNotice.disconnected();
        if(retain){
            long id=game.controlLost(SystemClock.elapsedRealtime());gameGuard(device).arm(game.target(),SystemClock.elapsedRealtime());
            routingWorker.schedule(()->watchGameReturn(device,id),500,java.util.concurrent.TimeUnit.MILLISECONDS);
            module.info("AACP reconnect retained foreground game; awaiting fresh peer playback");
        }else{game.disconnected();gameGuard(device).settle(SystemClock.elapsedRealtime());}
        AttChannel channel = channels.remove(device.getAddress()); if (channel != null) channel.close();
    }
    private BluetoothSocket socket(BluetoothDevice device) throws Exception {
        Object current = manager;
        if (current == null) throw new IOException("原生 AirPods 服务尚未初始化");
        BluetoothSocket socket = (BluetoothSocket) airPodsMethod(current, HostTargets.EXT_MANAGER_SOCKET).invoke(current, device);
        if (socket == null || !socket.isConnected()) throw new IOException("请先连接此 AirPods，模块不会另建 AACP 连接");
        return socket;
    }
    private BluetoothDevice device(String address) {
        if (!BluetoothAdapter.checkBluetoothAddress(address)) throw new IllegalArgumentException("请从原生 AirPods 页面打开高级设置");
        return BluetoothAdapter.getDefaultAdapter().getRemoteDevice(address);
    }
    private boolean control(BluetoothDevice device, int command, byte[] value) throws Exception {
        byte[] packet = Protocol.control(command, value);
        module.info("AACP write command="+Integer.toHexString(command)+" value="+Protocol.hex(value,0,value.length));
        synchronized (commandLock) {
            BluetoothSocket socket = socket(device);
            Handler worker = (Handler) airPodsField(manager, HostTargets.EXT_MANAGER_WORKER);
            if (worker == null) throw new IOException("原生工作线程不可用");
            java.util.concurrent.CompletableFuture<ControlWrite> written = new java.util.concurrent.CompletableFuture<>();
            if (!worker.post(() -> {
                try {
                    if (written.isCancelled()) return;
                    if (socket(device)!=socket) throw new IOException("耳机连接已变化，请重试");
                    long before;Map<Integer,ControlWrite> writes;
                    OutputStream output = socket.getOutputStream();
                    synchronized (output) {
                        if (written.isCancelled()) return;
                        if (socket(device) != socket) throw new IOException("耳机连接已变化，请重试");
                        synchronized(controlsLock){before=sequence;writes=controlWrites.computeIfAbsent(device.getAddress(),k->new ConcurrentHashMap<>());}
                        output.write(packet);
                        output.flush();
                    }
                    ControlWrite update=new ControlWrite(value,before,SystemClock.elapsedRealtime());
                    synchronized(controlsLock){
                        // A late completion from a closed session must not enter
                        // the replacement session. A report arriving during flush
                        // is already in states and can still confirm this write.
                        if(controlWrites.get(device.getAddress())!=writes||socket(device)!=socket)
                            throw new IOException("耳机连接已变化，设置结果未确认");
                        writes.put(command,update);
                    }
                    written.complete(update);
                } catch (Exception e) { written.completeExceptionally(e); }
            })) throw new IOException("原生工作线程已停止");
            ControlWrite update;
            try { update=written.get(2, java.util.concurrent.TimeUnit.SECONDS); }
            catch (java.util.concurrent.TimeoutException e) { written.cancel(false); throw new IOException("原生发送队列繁忙，已取消未发送的操作",e); }
            refreshAfterControl(device,socket,worker,update);
            synchronized (controlsLock) {
                Control observed=states.getOrDefault(device.getAddress(),Map.of()).get(command);
                return update.state(observed==null?null:observed.value,observed==null?0:observed.received,SystemClock.elapsedRealtime())==ControlWrite.CONFIRMED;
            }
        }
    }
    private CustomEq displayedEq(String address){
        synchronized(controlsLock){
            Control report=eqReports.get(address);ControlWrite write=eqWrites.get(address);
            int state=write==null?0:write.state(report==null?null:report.value,report==null?0:report.received,SystemClock.elapsedRealtime());
            byte[] value=ControlWrite.displayedValue(report==null?null:report.value,write==null?null:write.expected(),state);
            return value==null?null:CustomEq.fromValue(value);
        }
    }
    private void patchEq(BluetoothDevice device,String field,int value)throws Exception{
        synchronized(commandLock){
            String address=device.getAddress();BluetoothSocket expected=socket(device);long before;
            synchronized(controlsLock){before=sequence;}
            CustomEq current=displayedEq(address),next=(current==null?CustomEq.flat():current).patch(field,value);
            sendFrames(device,()->sessions.get(address)==expected,next.packet());
            synchronized(controlsLock){
                if(sessions.get(address)!=expected)throw new IOException("耳机连接已变化");
                eqWrites.put(address,new ControlWrite(next.value(),before,SystemClock.elapsedRealtime()));
            }
            requestState(device,800);
        }
    }
    private String stemKey(String address){return "stem/"+address;}
    private StemConfig savedStem(String address){
        String saved=context.getSharedPreferences("colorpods",0).getString(stemKey(address),null);
        try{return saved==null?StemConfig.defaults():StemConfig.decode(saved);}
        catch(IllegalArgumentException e){module.error("Invalid saved stem configuration",e);return StemConfig.defaults();}
    }
    private void applyStem(BluetoothDevice device,BluetoothSocket expected,StemConfig config)throws Exception{
        String address=device.getAddress();long before;synchronized(controlsLock){before=sequence;}
        var playbackSession=pausedSessions.capture(address);
        sendFrames(device,()->sessions.get(address)==expected&&(config.mask()==0||stemRouteLocal(device)),config.packet());
        boolean bound=pausedSessions.runIfCurrent(playbackSession,()->sessions.get(address)==expected,()->{
            synchronized(controlsLock){
                Control report=states.getOrDefault(address,Map.of()).get(0x39);
                int mask=report!=null&&report.received>before?(report.value[0]&255):config.mask();
                stemBindings.put(address,new StemBinding(config,expected,new StemConfig.Dispatch(config,mask<=15?mask:0),playbackSession));
            }
        });
        if(!bound)throw new IOException("耳机连接已变化");
    }
    private void configureStem(BluetoothDevice device,int side,int type,int action)throws Exception{
        synchronized(commandLock){
            String address=device.getAddress();BluetoothSocket expected=socket(device);
            StemConfig old=savedStem(address),next=old.with(side,type,action);
            boolean local=stemRouteLocal(device);
            if(local)applyStem(device,expected,next);
            else {
                try{suspendStem(device);}catch(Exception e){module.info("Stem configuration deferred to local route: "+e.getMessage());}
                stemBindings.remove(address);
            }
            if(!context.getSharedPreferences("colorpods",0).edit().putString(stemKey(address),next.encode()).commit()){
                if(local)try{applyStem(device,expected,old);}catch(Exception e){module.error("Stem configuration rollback failed",e);}
                throw new IOException("无法保存耳柄配置");
            }
        }
    }
    private void restoreStem(BluetoothDevice device,BluetoothSocket expected){
        synchronized(commandLock){
            if(sessions.get(device.getAddress())!=expected||!stemRouteLocal(device)||stemBindings.containsKey(device.getAddress())
                    ||!context.getSharedPreferences("colorpods",0).contains(stemKey(device.getAddress())))return;
            try{applyStem(device,expected,savedStem(device.getAddress()));}
            catch(Exception e){module.info("Stem configuration restore unavailable: "+e.getMessage());}
        }
    }
    private void suspendStem(BluetoothDevice device)throws Exception{
        synchronized(commandLock){
            String address=device.getAddress();StemBinding binding=stemBindings.get(address);
            if(binding==null)return;
            if(binding.config.mask()==0){stemBindings.remove(address,binding);return;}
            sendFrames(device,()->sessions.get(address)==binding.socket&&!stemRouteLocal(device),StemConfig.defaults().packet());
            stemBindings.remove(address,binding);
        }
    }
    private boolean stemRouteLocal(BluetoothDevice device){
        boolean remoteOwner=handoff.remoteOwns(device.getAddress()),call=remoteCall(device);
        AudioSource audio = audioSource(device.getAddress());
        if (!audio.recognized()) return false;
        // An idle Mac remains the selected device; NONE is not a local takeover.
        try{String source=audio.address();String self=source==null||Routing.NO_SOURCE.equals(source)?null:localAddress();return StemConfig.localRoute(remoteOwner,call,source,self);}
        catch(IOException ignored){return false;}
    }
    boolean stemPacket(byte[] bytes,int length,BluetoothDevice device,BluetoothSocket reader){
        if(device==null||!StemConfig.isPressPacket(bytes,length))return false;
        try{
            StemConfig.Press press=StemConfig.parse(bytes,length);StemBinding binding=stemBindings.get(device.getAddress());
            if(binding==null||reader!=null&&binding.socket!=reader||!stemActive(device,binding)||!binding.dispatch.handles(press))return false;
            routingWorker.execute(()->stemPress(device,binding,press));return true;
        }catch(IllegalArgumentException ignored){return false;}
    }
    private boolean stemActive(BluetoothDevice device,StemBinding binding){
        if(stemBindings.get(device.getAddress())!=binding||sessions.get(device.getAddress())!=binding.socket||!binding.socket.isConnected()
                ||!pausedSessions.current(binding.playbackSession)
                ||!stemRouteLocal(device))return false;
        android.media.AudioManager audio=context.getSystemService(android.media.AudioManager.class);
        if(audio==null||audio.getMode()!=android.media.AudioManager.MODE_NORMAL)return false;
        return true;
    }
    private void stemPress(BluetoothDevice device,StemBinding binding,StemConfig.Press press){
        try{
            if(!stemActive(device,binding))return;
            int action=binding.dispatch.take(press,SystemClock.elapsedRealtime());
            if(action==StemConfig.DEFAULT||action==StemConfig.NONE)return;
            if(action==StemConfig.CYCLE){
                ListeningModeNotice mode=modeNotices.get(device.getAddress());
                Control modes=states.getOrDefault(device.getAddress(),Map.of()).get(0x1a),off=states.getOrDefault(device.getAddress(),Map.of()).get(0x34);
                if(mode==null||modes==null)return;
                int mask=modes.value[0]&255;if(off!=null&&off.value[0]==2)mask&=~1;
                int next=StemConfig.nextMode(mode.mode(),mask);
                sendFrames(device,()->stemActive(device,binding),new byte[]{4,0,4,0,9,0,0x0d,(byte)next,0,0,0});
            }else if(action==StemConfig.ASSISTANT){
                pausedSessions.runIfCurrent(binding.playbackSession,()->stemActive(device,binding),()->{
                    try{DefaultAssistant.launch(context);}catch(IOException e){throw new IllegalStateException(e.getMessage(),e);}
                });
            }
            else {
                int key=switch(action){case StemConfig.PLAY_PAUSE->android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;case StemConfig.NEXT->android.view.KeyEvent.KEYCODE_MEDIA_NEXT;case StemConfig.PREVIOUS->android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS;default->throw new IllegalArgumentException("未知的媒体动作");};
                android.media.AudioManager audio=context.getSystemService(android.media.AudioManager.class);
                pausedSessions.runIfCurrent(binding.playbackSession,()->stemActive(device,binding),()->{
                    long now=SystemClock.uptimeMillis();
                    for(int phase:new int[]{android.view.KeyEvent.ACTION_DOWN,android.view.KeyEvent.ACTION_UP})audio.dispatchMediaKeyEvent(new android.view.KeyEvent(now,now,phase,key,0));
                });
            }
        }catch(Exception e){module.error("Stem action unavailable",e);}
    }
    private void refreshAfterControl(BluetoothDevice device,BluetoothSocket expected,Handler worker,ControlWrite latest){
        String address=device.getAddress();controlRefreshes.put(address,latest);
        worker.postDelayed(()->{
            synchronized(controlsLock){
                // Coalesce a burst of setting changes into one refresh, scoped
                // to the same connection. Confirmation never blocks a writer.
                if(!controlRefreshes.remove(address,latest))return;
                Map<Integer,Control> observed=states.getOrDefault(address,Map.of());boolean waiting=false;
                for(var e:controlWrites.getOrDefault(address,Map.of()).entrySet()){
                    Control state=observed.get(e.getKey());
                    if(e.getValue().state(state==null?null:state.value,state==null?0:state.received,SystemClock.elapsedRealtime())==ControlWrite.WAITING){waiting=true;break;}
                }
                if(!waiting)return;
            }
            try{
                if(socket(device)!=expected)return;
                OutputStream output=expected.getOutputStream();synchronized(output){output.write(Protocol.requestState());output.flush();}
            }catch(Exception e){module.info("AACP background state refresh unavailable: "+e.getMessage());}
        },800);
    }
    private boolean multiActive(){
        if(context==null||!nativeLoaded||!context.getSharedPreferences("colorpods",0).getBoolean("multipoint",true))return false;
        long[] s=NativeBridge.status();return s[0]!=0&&s[1]!=0&&s[3]>0;
    }
    private void routeFailure(BluetoothDevice device,Exception e){routeNotices.put(device.getAddress(),"多设备协同："+e.getMessage());module.error("Smart Routing operation failed",e);}
    private boolean canSendToPeer(String address,String self,String target,BluetoothSocket expected){
        if(expected==null||sessions.get(address)!=expected||self.equals(target))return false;
        var records=peerRecords.getOrDefault(address,java.util.List.of());
        return !Routing.localRoleLost(self,records)
                &&records.stream().anyMatch(peer->peer.active()&&target.equals(peer.address()));
    }
    private void announce(BluetoothDevice device){
        if(!multiActive())return;
        routingWorker.execute(()->{
            try{
                if(!multiActive())return;
                String address=device.getAddress(),self=localAddress();
                BluetoothSocket expected=sessions.get(address);
                var records=peerRecords.getOrDefault(address,java.util.List.of());
                if(expected==null)return;
                var current=Routing.localRoleLost(self,records)?List.<String>of():Routing.activePeers(self,records);
                announced.removeIf(key->key.startsWith(address+"/")&&!current.contains(key.substring(key.indexOf('/')+1)));
                for(String target:current){
                    String key=address+"/"+target;if(!announced.add(key))continue;
                    try{
                        sendFrames(device,()->multiActive()&&canSendToPeer(address,self,target,expected),
                                Routing.streamingInfo(self,target,reportLocalMedia(address,self)),Routing.introduce(self,target));
                        module.info("TiPi peer introduction sent");
                    }
                    catch(Exception e){announced.remove(key);throw e;}
                }
            }catch(Exception e){routeFailure(device,e);}
        });
    }
    private void sendFrames(BluetoothDevice device,byte[]...frames)throws Exception{sendFrames(device,()->true,frames);}
    private void sendFrames(BluetoothDevice device,java.util.function.BooleanSupplier valid,byte[]...frames)throws Exception{
        sendFrames(device,valid,()->{},frames);
    }
    private void sendFrames(BluetoothDevice device,java.util.function.BooleanSupplier valid,Runnable beforeWrite,byte[]...frames)throws Exception{
        synchronized(commandLock){
            BluetoothSocket socket=socket(device);Handler worker=(Handler)airPodsField(manager,HostTargets.EXT_MANAGER_WORKER);
            java.util.concurrent.CompletableFuture<Void> sent=new java.util.concurrent.CompletableFuture<>();
            if(worker==null||!worker.post(()->{
                try{if(sent.isCancelled())return;
                    if(socket(device)!=socket||sessions.get(device.getAddress())!=socket||!valid.getAsBoolean())throw new IOException("控制连接或切换任务已变化");
                    OutputStream out=socket.getOutputStream();
                    synchronized(out){
                        if(sent.isCancelled())return;
                        if(sessions.get(device.getAddress())!=socket||!valid.getAsBoolean())
                            throw new IOException("控制连接或切换任务已变化");
                        beforeWrite.run();
                        for(byte[] frame:frames){
                            if(sent.isCancelled())return;
                            if(sessions.get(device.getAddress())!=socket||!valid.getAsBoolean())
                                throw new IOException("控制连接或切换任务已变化");
                            out.write(frame);
                        }
                        out.flush();
                    }
                    sent.complete(null);}
                catch(Exception e){sent.completeExceptionally(e);}
            }))throw new IOException("原生工作线程已停止");
            try{sent.get(2,java.util.concurrent.TimeUnit.SECONDS);}
            catch(java.util.concurrent.TimeoutException e){sent.cancel(false);throw new IOException("原生发送队列繁忙，已取消未发送的操作",e);}
        }
    }
    private void requestState(BluetoothDevice device, long delay) {
        try {
            Handler worker=(Handler)airPodsField(manager,HostTargets.EXT_MANAGER_WORKER);BluetoothSocket expected=socket(device);
            if(worker!=null)worker.postDelayed(()->{
                try { if(socket(device)!=expected)return;OutputStream out=expected.getOutputStream();synchronized(out){out.write(Protocol.requestState());out.flush();} }
                catch(Exception ignored){}
            },delay);
        } catch(Exception ignored){}
    }
    void nativeCaseBatteryChanged(String address) {
        caseBatteryBle.nativeChanged(address);
    }

    private interface CaseTask { void run(Object manager) throws Exception; }

    private void onCaseWorker(BluetoothDevice device, BluetoothSocket expected, CaseTask task) {
        Object current = manager;
        if (current == null) return;
        try {
            Handler worker = (Handler) airPodsField(current, HostTargets.EXT_MANAGER_WORKER);
            if (worker != null) worker.post(() -> {
                if (sessions.get(device.getAddress()) != expected || !expected.isConnected()) return;
                try { task.run(current); }
                catch (Exception e) { module.error("AirPods case battery worker failed", e); }
            });
        } catch (ReflectiveOperationException e) {
            module.error("AirPods case battery worker unavailable", e);
        }
    }
    private AttChannel channel(BluetoothDevice device) throws Exception {
        String address = device.getAddress();
        synchronized (attConnectLock) {
            BluetoothSocket expected = socket(device);
            long[] identity = nativeLoaded ? NativeBridge.status() : null;
            if (identity == null || identity[0] == 0 || identity[1] == 0 || identity[3] == 0)
                throw new IOException("尚未确认 Apple 身份已提交。启用后请重启蓝牙，再连接耳机");
            AttChannel existing = channels.get(address);
            if (existing != null && existing.alive()) return existing;
            if (existing != null) existing.close();
            // The ATT connect may take several seconds. Keep the AACP reader
            // and lifecycle free to process Bluetooth state during that wait.
            AttChannel created = new AttChannel(device);
            try {
                synchronized (this) {
                    if (socket(device) != expected) throw new IOException("耳机连接已变化，请重新读取");
                    channels.put(address, created);
                }
                return created;
            } catch (Exception e) {
                created.close();
                throw e;
            }
        }
    }
    private Bundle status(String address) {
        Bundle result = new Bundle(); result.putBoolean("manager", manager != null);
        result.putInt("controlConfirmationVersion",1);result.putInt("routingVersion",3);result.putInt("handoffNoticeVersion",2);result.putInt("gameReturnVersion",6);
        result.putInt("listeningModeNoticeVersion",1);
        result.putInt("advancedControlsVersion",2);
        result.putInt("headMotionVersion",4);
        result.putInt("caseBatteryVersion", caseBatteryPublisher == null ? 0 : 1);
        ListeningModeNotice modeNotice=address==null?null:modeNotices.get(address);
        result.putInt("listeningMode",modeNotice==null?0:modeNotice.mode());
        result.putBoolean("native", nativeLoaded);
        if (nativeLoaded) result.putLongArray("nativeStatus", NativeBridge.status());
        result.putBoolean("multipoint",context!=null&&context.getSharedPreferences("colorpods",0).getBoolean("multipoint",true));
        result.putBoolean("autoMedia",context!=null&&context.getSharedPreferences("colorpods",0).getBoolean("autoMedia",true));
        result.putBoolean("autoGameReturn",context!=null&&context.getSharedPreferences("colorpods",0).getBoolean("autoGameReturn",false));
        if (address != null && BluetoothAdapter.checkBluetoothAddress(address)) {
            CaseBattery.Display battery = caseBattery.display(address, SystemClock.elapsedRealtime());
            result.putInt("caseBatteryLevel", battery.level());
            result.putInt("caseBatteryStatus", battery.status());
            result.putString("caseBatterySource", battery.source().name());
            result.putInt("controlSessions",sessionCounts.getOrDefault(address,0));result.putInt("controlDrops",sessionDrops.getOrDefault(address,0));
            result.putLong("controlOpenedAt",openedAt.getOrDefault(address,0L));Claim claim=claims.get(address);result.putInt("routePhase",claim==null?0:claim.phase);
            BluetoothDevice device = device(address);
            result.putBoolean("controlRecoveryAvailable", canConnectControl(device));
            try { result.putBoolean("connected", Boolean.TRUE.equals(Reflect.call(device, "isConnected", new Class[0]))); } catch (Exception ignored) {}
            try {
                socket(device);
                result.putBoolean("connected", true);
                result.putBoolean("controlReady", true);
                result.putLong("controlReadyAt", SystemClock.elapsedRealtime());
                if(requested.add(address))requestState(device,100);
            }
            catch (Exception e) { result.putString("channelDetail", e.getMessage()); }
            List<Routing.Peer> records;
            AudioSource source;
            synchronized(controlsLock){
                records = peerRecords.getOrDefault(address, List.of());
                source = audioSource(address);
                Map<Integer,Control> observed=states.getOrDefault(address,Map.of());
                Bundle controls=new Bundle(),pending=new Bundle(),updates=new Bundle();
                for(var e:observed.entrySet())controls.putByteArray(Integer.toHexString(e.getKey()),e.getValue().value.clone());
                long now=SystemClock.elapsedRealtime();
                for(var e:controlWrites.getOrDefault(address,Map.of()).entrySet()){
                    String key=Integer.toHexString(e.getKey());ControlWrite write=e.getValue();Control current=observed.get(e.getKey());
                    int state=write.state(current==null?null:current.value,current==null?0:current.received,now);
                    Bundle update=new Bundle();update.putInt("state",state);update.putLong("deadline",write.deadline);update.putByteArray("expected",write.expected());updates.putBundle(key,update);
                    if(state==ControlWrite.WAITING)pending.putByteArray(key,write.expected());
                }
                result.putBundle("controls",controls);result.putBundle("pendingControls",pending);result.putBundle("controlUpdates",updates);
                CustomEq eq=displayedEq(address);result.putBoolean("eqKnown",eq!=null);eq=eq==null?CustomEq.flat():eq;
                result.putIntArray("customEq",new int[]{eq.state(),eq.low(),eq.mid(),eq.high()});
                Control eqReport=eqReports.get(address);ControlWrite eqWrite=eqWrites.get(address);
                result.putInt("eqConfirmation",eqWrite==null?0:eqWrite.state(eqReport==null?null:eqReport.value,eqReport==null?0:eqReport.received,now));
            }
            result.putIntArray("stemActions",savedStem(address).values());
            result.putBundle("headMotion",headMotion.status(address));
            StemBinding binding=stemBindings.get(address);result.putBoolean("stemReady",binding!=null&&binding.socket==sessions.get(address));
            result.putStringArray("peers", records.stream().map(Routing.Peer::address).toArray(String[]::new));
            result.putBoolean("audioSourceKnown", source.reported() && source.recognized());
            result.putString("audioSource", source.recognized() ? source.address() : null);
            result.putInt("audioSourceType", source.type());
            result.putString("selectedAudioHost",Routing.selectedHost(records));
            Bundle types=new Bundle();for(var e:peerTypes.getOrDefault(address,Map.of()).entrySet())types.putString(e.getKey(),e.getValue());result.putBundle("peerTypes",types);
            result.putString("routeNotice",routeNotices.get(address));
            result.putBoolean("remoteAudioOwner",handoff.remoteOwns(address));
            GameReturnState game=gameReturns.get(address);result.putBoolean("gameReturnPending",game!=null&&game.pending());
            result.putBoolean("gameReturning",game!=null&&game.returning());
            try {
                String self=localAddress();
                result.putString("selfAddress",self);
                List<String> active = Routing.localRoleLost(self, records) ? List.of() : Routing.activePeers(self, records);
                result.putStringArray("activeRoutingPeers",active.toArray(new String[0]));
            } catch (IOException ignored) {}
        }
        return result;
    }
    private String localAddress() throws IOException {
        // Bluetooth owns the controller address but does not request the public
        // LOCAL_MAC_ADDRESS permission. Read its initialized AdapterProperties,
        // inside that same process, instead of using the redacted app API.
        try {
            ClassLoader loader = context.getClassLoader();
            Class<?> serviceClass = HostTargets.typeOrNull(HostTargets.BT_ADAPTER_SERVICE_CLASS, loader);
            if (serviceClass == null) throw new IOException("DexKit AdapterService target unresolved");
            java.lang.reflect.Field field = HostTargets.fieldOrNull(HostTargets.BT_ADAPTER_SERVICE_FIELD, loader);
            if (field == null) throw new IOException("DexKit AdapterService field unresolved");
            Object service = field.get(null);
            if(service==null)throw new IOException("系统蓝牙控制器尚未初始化");
            Object properties=Reflect.call(service,"getAdapterProperties",new Class[0]);
            byte[] bytes=(byte[])Reflect.field(properties,"mAddress");
            if(bytes==null||bytes.length!=6)throw new IOException("系统蓝牙控制器地址尚未就绪");
            String address=Routing.mac(bytes,0,false);
            if(address.equals("02:00:00:00:00:00")||address.equals("00:00:00:00:00:00"))throw new IOException("系统返回了无效的控制器地址");
            return address;
        }catch(ReflectiveOperationException e){throw new IOException("此系统的蓝牙控制器地址接口不受支持",e);}
    }
    private Bundle quickAudio(Bundle request) throws Exception {
        String address = spatial.mediaAddress();
        String action = request.getString("action", "status");
        boolean status = action.equals("status");
        if (!status && !java.util.Objects.equals(address, request.getString("address"))) {
            throw new IOException("媒体输出已切换");
        }
        BluetoothSocket session = address == null ? null : sessions.get(address);
        if (session == null || !session.isConnected()) {
            if (status) return new Bundle();
            throw new IOException("耳机控制连接尚未就绪");
        }
        BluetoothDevice device = device(address);
        Object airPods = manager;
        if (airPods == null) return new Bundle();
        java.util.function.BooleanSupplier current = () -> sessions.get(address) == session
                && session.isConnected() && address.equals(spatial.mediaAddress());
        Bundle result = quickAudioStatus(airPods, device);
        if (status) return current.getAsBoolean() ? result : new Bundle();

        int selection = request.getInt("selection", -1);
        switch (action) {
            case "listening" -> {
                if (!QuickAudioState.hasMode(result.getInt("listeningModes"), selection)) {
                    throw new IOException("当前 AirPods 无法切换到该聆听模式");
                }
                withNativeAudioOutput(device, session, current, () -> Boolean.TRUE.equals(
                        Reflect.call(airPods, "setNoiseMode",
                                new Class<?>[]{BluetoothDevice.class, int.class}, device, selection)));
            }
            case "conversation" -> {
                if (result.getInt("conversation", -1) < 0 || (selection != 0 && selection != 1)) {
                    throw new IOException("当前 AirPods 无法切换对话感知");
                }
                withNativeAudioOutput(device, session, current, () -> Boolean.TRUE.equals(
                        Reflect.call(airPods, "setExtendFeatureStatus",
                                new Class<?>[]{BluetoothDevice.class, int.class, int.class},
                                device, QuickAudioState.NATIVE_CONVERSATION, selection)));
            }
            case "spatial" -> {
                if (!result.containsKey("spatial")) throw new IOException("空间音频尚未就绪");
                spatial.selectFromVolumePanel(address, selection, current);
            }
            default -> throw new IllegalArgumentException("未知的耳机快捷控制");
        }
        return current.getAsBoolean() ? quickAudioStatus(airPods, device) : new Bundle();
    }

    private void withNativeAudioOutput(BluetoothDevice device, BluetoothSocket expected,
                                       java.util.function.BooleanSupplier current,
                                       java.util.concurrent.Callable<Boolean> action) throws Exception {
        synchronized (commandLock) {
            if (socket(device) != expected) throw new IOException("耳机连接已变化，请重试");
            synchronized (expected.getOutputStream()) {
                if (!current.getAsBoolean()) throw new IOException("媒体输出已切换");
                if (!action.call()) throw new IOException("系统蓝牙未能切换耳机设置");
            }
        }
    }

    private Bundle quickAudioStatus(Object airPods, BluetoothDevice device) throws ReflectiveOperationException {
        String address = device.getAddress();
        Bundle result = new Bundle();
        result.putString("address", address);
        int listening = (int) Reflect.call(airPods, "getNoiseMode", new Class<?>[]{BluetoothDevice.class}, device);
        if (listening < 1) {
            ListeningModeNotice notice = modeNotices.get(address);
            if (notice != null && notice.mode() > 0) listening = notice.mode();
        }
        int features = (int) Reflect.call(airPods, "getDeviceExtendFeatureMask",
                new Class<?>[]{BluetoothDevice.class}, device);
        int conversation = (int) Reflect.call(airPods, "getExtendFeatureStatus",
                new Class<?>[]{BluetoothDevice.class, int.class}, device, QuickAudioState.NATIVE_CONVERSATION);
        result.putInt("listening", listening);
        if (conversation == 0 || conversation == 1) result.putInt("conversation", conversation);
        synchronized (controlsLock) {
            Map<Integer, Control> reports = states.getOrDefault(address, Map.of());
            result.putInt("listeningModes", QuickAudioState.listeningModes(listening, features,
                    quickAudioValue(reports, 0x1a), quickAudioValue(reports, 0x34),
                    quickAudioValue(reports, 0x2e) >= 0));
        }
        Bundle spatialStatus = spatial.status(address);
        if (spatialStatus.containsKey("mode")) {
            result.putInt("spatial", spatialStatus.getInt("mode"));
            result.putBoolean("trackingAvailable", nativeLoaded);
        }
        return result;
    }

    private static int quickAudioValue(Map<Integer, Control> reports, int command) {
        Control report = reports.get(command);
        byte[] value = Protocol.reportedValue(command, report == null ? null : report.value);
        return value == null ? -1 : value[0] & 255;
    }

    private boolean outputPending() {
        CompletableFuture<Bundle> pending = outputSelection;
        return pending != null && !pending.isDone();
    }

    private Bundle selectMediaOutput(Bundle request) throws Exception {
        long token = request.getLong("token");
        if (token <= 0) throw new IllegalArgumentException("缺少音频选择请求");
        String action = request.getString("action", "select");
        if (action.equals("cancel")) {
            routingWorker.execute(() -> {
                if (token < outputToken) return;
                outputToken = token;
                if (outputPending()) outputSelection.cancel(false);
            });
            return new Bundle();
        }
        if (!action.equals("select")) throw new IllegalArgumentException("未知的音频选择操作");
        String address = request.getString("address");
        if (!BluetoothAdapter.checkBluetoothAddress(address)) throw new IOException("无效的耳机地址");
        BluetoothDevice target = device(address);
        if (!AudioLinks.pairedAirPods(target)) throw new IOException("请先配对 AirPods");
        CompletableFuture<Bundle> result = new CompletableFuture<>();
        routingWorker.execute(() -> {
            if (result.isDone()) return;
            if (token <= outputToken) {
                result.cancel(false);
                return;
            }
            outputToken = token;
            if (outputPending()) outputSelection.cancel(false);
            outputSelection = result;
            pendingPlayback = null;
            for (Claim claim : claims.values()) {
                if (!claim.automatic) continue;
                claim.result.cancel(false);
                handoff.cancel(claim.ticket);
            }
            module.info("Media picker requested AirPods reconnect");
            prepareMediaOutput(target, result, SystemClock.elapsedRealtime() + OUTPUT_SELECT_MS);
        });
        try { return result.get(OUTPUT_SELECT_MS + 1500, TimeUnit.MILLISECONDS); }
        finally { if (!result.isDone()) result.cancel(false); }
    }

    private void prepareMediaOutput(BluetoothDevice target, CompletableFuture<Bundle> result, long deadline) {
        if (result.isDone()) return;
        if (context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) != android.content.pm.PackageManager.PERMISSION_GRANTED
                || target.getBondState() != BluetoothDevice.BOND_BONDED || !BluetoothAdapter.getDefaultAdapter().isEnabled()
                || SystemClock.elapsedRealtime() >= deadline) {
            result.completeExceptionally(new IOException("等待 AirPods 媒体输出超时"));
            return;
        }
        if (target.getAddress().equals(spatial.mediaAddress())) {
            Bundle selected = new Bundle();
            selected.putBoolean("selected", true);
            result.complete(selected);
            module.info("Media picker confirmed AirPods as system output");
            return;
        }
        try {
            AudioLinks.prepare(context, target, () -> !result.isDone()).whenComplete((ready, error) -> {
                if (result.isDone()) return;
                if (error != null) result.completeExceptionally(error);
                else routingWorker.schedule(() -> prepareMediaOutput(target, result, deadline), 250, TimeUnit.MILLISECONDS);
            });
        } catch (RuntimeException e) { result.completeExceptionally(e); }
    }

    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
        if (code == INTERFACE_TRANSACTION) { reply.writeString(BridgeClient.DESCRIPTOR); return true; }
        if (code < BridgeClient.STATUS || code > BridgeClient.MEDIA_OUTPUT) return false;
        data.enforceInterface(BridgeClient.DESCRIPTOR);
        Context c = context;
        int caller = Binder.getCallingUid();
        if (c == null || !(code == BridgeClient.QUICK_AUDIO || code == BridgeClient.MEDIA_OUTPUT
                ? isSystemPackageUid(c, "com.android.systemui", caller) : mayControl(c, caller))) {
            throw new SecurityException("Untrusted Bluetooth bridge caller");
        }
        if (data.dataAvail() > 8192) throw new IllegalArgumentException("Request too large");
        Bundle request = data.readBundle(getClass().getClassLoader()); data.enforceNoDataAvail();
        Bundle result;
        long identity = Binder.clearCallingIdentity();
        try {
            if (request == null) throw new IllegalArgumentException("Missing request");
            String address = request.getString("address");
            result = new Bundle();
            switch (code) {
                case BridgeClient.STATUS -> {
                    if (BluetoothAdapter.checkBluetoothAddress(address)) headMotion.heartbeat(address, request.getString("headMotionOwner", ""));
                    if(request.getBoolean("refreshControls"))sendFrames(device(address),Protocol.requestState());
                    result=status(address);if(request.getBoolean("audioState")&&BluetoothAdapter.checkBluetoothAddress(address))result.putBoolean("audioReady",AudioLinks.ready(c,device(address)));
                    if(request.getBoolean("gameState")){
                        GameReturnState.Target game=currentGame();result.putBoolean("foregroundGame",game!=null);
                        if(game!=null){result.putString("gamePackage",game.packageName());result.putInt("gamePlayers",game.players().size());}
                        result.putBoolean("gameDetectionError",gameWarning);
                    }
                }
                case BridgeClient.VENDOR -> {
                    if (!nativeLoaded) throw new IOException("原生 VendorID Hook 未加载");
                    boolean enable = request.getBoolean("enabled");
                    if (!c.getSharedPreferences("colorpods", 0).edit().putBoolean("vendor", enable).commit()) throw new IOException("无法保存设置");
                    if(!enable)handoffNotices.values().forEach(HandoffNotice::reset);
                    if(!enable)gameReturns.values().forEach(GameReturnState::disconnected);
                    NativeBridge.setEnabled(enable);
                    for (AttChannel channel : channels.values()) channel.close(); channels.clear();
                    result = status(address); result.putBoolean("restartRequired", true);
                }
                case BridgeClient.CONTROL -> {
                    BluetoothDevice device = device(address); int command = request.getInt("command");
                    byte[] value = request.getByteArray("value");
                    boolean confirmed=control(device, command, value);result=status(address);result.putBoolean("controlConfirmed",confirmed);
                }
                case BridgeClient.EQ_PATCH -> {
                    patchEq(device(address),request.getString("field",""),request.getInt("value",-1));result=status(address);
                }
                case BridgeClient.STEM_CONFIG -> {
                    configureStem(device(address),request.getInt("side"),request.getInt("press",-1),request.getInt("action",-1));result=status(address);
                }
                case BridgeClient.ATT_READ -> {
                    int handle = request.getInt("handle"); AttCodec.validateHandle(handle);
                    result.putByteArray("value", channel(device(address)).read(handle));
                }
                case BridgeClient.ATT_PATCH -> {
                    int handle = request.getInt("handle"); AttCodec.validateHandle(handle);
                    AttChannel channel = channel(device(address));
                    synchronized (channel) {
                        byte[] current = channel.read(handle);
                        byte[] updated = AttCodec.patch(handle, current, request.getString("field", ""), request.getFloat("value", Float.NaN));
                        channel.write(handle, updated);
                        byte[] verified = channel.read(handle);
                        String field = request.getString("field", "");
                        float expected = request.getFloat("value", Float.NaN);
                        if (Math.abs(AttCodec.value(handle, verified, field) - expected) > 0.015f) throw new IOException("耳机未应用该调节值");
                        result.putByteArray("value", verified);
                    }
                }
                case BridgeClient.ROUTE -> {
                    // Game return requests are created internally with a captured
                    // foreground-game ticket, never accepted from Binder callers.
                    if(request.getBoolean("gameReturn")||request.containsKey("audioOnly")||request.containsKey("audioUid"))throw new IOException("自动音轨路由仅由有效的本机播放事件触发");
                    java.util.concurrent.CompletableFuture<Bundle> action=queueRoute(device(address),new Bundle(request),null);
                    try{result=action.get(25,java.util.concurrent.TimeUnit.SECONDS);}catch(java.util.concurrent.TimeoutException e){action.cancel(false);throw new IOException("音频切换超时，操作已取消",e);}
                }
                case BridgeClient.MULTIPOINT -> {
                    String key=request.containsKey("autoGameReturn")?"autoGameReturn":request.containsKey("autoMedia")?"autoMedia":"multipoint";
                    boolean value=request.getBoolean(key.equals("multipoint")?"enabled":key);
                    if(!c.getSharedPreferences("colorpods",0).edit().putBoolean(key,value).commit())throw new IOException("无法保存设置");
                    if(!value){for(Claim claim:claims.values())if(key.equals("multipoint")||key.equals("autoGameReturn")&&claim.gameReturn||key.equals("autoMedia")&&claim.automatic&&!claim.gameReturn){claim.result.cancel(false);handoff.cancel(claim.ticket);}if(key.equals("multipoint")){for(String target:sessions.keySet())handoff.cancel(target);validationClaims.clear();}}
                    if(!value&&!key.equals("autoMedia"))gameReturns.values().forEach(GameReturnState::disconnected);
                    if(value&&key.equals("autoGameReturn"))routingWorker.execute(()->{
                        try{
                            String self=localAddress();
                            for(String target:sessions.keySet()){
                                AudioSource source = audioSource(target);
                                if(source.recognized()&&source.type()!=AudioSource.CALL&&!handoff.remoteOwns(target)&&!handoff.claiming(target)
                                        &&Routing.locallySelected(self,source.address(),source.type(),peerRecords.getOrDefault(target,List.of())))
                                    gameReturns.computeIfAbsent(target,k->new GameReturnState()).selectedLocalIdle();
                            }
                        }catch(IOException ignored){}
                    });
                    if(key.equals("multipoint")){announced.clear();if(value)announce(device(address));else handoffNotices.values().forEach(HandoffNotice::reset);}result=status(address);
                }
                case BridgeClient.MODE_NOTICE -> {
                    ListeningModeNotice state=modeNotices.get(address);
                    long id=request.getLong("noticeId"),now=SystemClock.elapsedRealtime();
                    if(request.getBoolean("acknowledge")){
                        result.putBoolean("acknowledged",state!=null&&state.acknowledge(id,now));
                        break;
                    }
                    ListeningModeNotice.Event event=state==null?null:state.pending(id,now);
                    if(event!=null){
                        result.putBoolean("available",true);result.putLong("noticeId",event.id());
                        result.putLong("expiresAt",event.at()+HandoffNotice.MAX_AGE_MS);
                        result.putString("title",ListeningModeNotice.title(event.mode()));
                    }
                }
                case BridgeClient.SPATIAL -> result=spatial.command(address,request);
                case BridgeClient.QUICK_AUDIO -> result = quickAudio(request);
                case BridgeClient.MEDIA_OUTPUT -> result = selectMediaOutput(request);
                case BridgeClient.HEAD_MOTION -> {
                    device(address); // Validate the address before reading/saving device-specific state.
                    String action=request.getString("action", "");
                    switch(action) {
                        case "configure" -> headMotion.configure(address, request.getString("field", ""), request.getBoolean("value"));
                        case "start", "stop" -> headMotion.test(address, request.getString("owner"), action.equals("start"));
                        default -> throw new IllegalArgumentException("未知头部操控操作");
                    }
                    result=status(address);
                }
                case BridgeClient.HANDOFF_NOTICE -> {
                    HandoffNotice state=handoffNotices.get(address);
                    long id=request.getLong("noticeId"),now=SystemClock.elapsedRealtime();
                    if(request.getBoolean("acknowledge")){
                        boolean accepted=state!=null&&multiActive()&&state.acknowledge(id,now);
                        result.putBoolean("acknowledged",accepted);
                        if(accepted)module.info("Handoff capsule accepted by system: id="+id);
                        break;
                    }
                    HandoffNotice.Event event=state==null||!multiActive()?null:state.pending(id,now);
                    if(event!=null){result.putBoolean("available",true);result.putBoolean("remote",event.remote());result.putLong("noticeId",event.id());
                        result.putLong("expiresAt",event.at()+HandoffNotice.MAX_AGE_MS);
                        result.putBoolean("canUndo",state.undoable(event.id(),now)!=null&&handoff.remoteOwns(address));
                        result.putString("source",event.source());
                        String title=switch(event.type()){
                            case LOCAL -> "已切回此手机";
                            case DISCONNECTED -> "耳机已断开连接";
                            case REMOTE -> {
                                String kind=state.disconnectedPeerKind(event);
                                if(kind==null)kind=peerTypes.getOrDefault(address,Map.of()).get(event.source());
                                yield HandoffNotice.title(kind);
                            }
                        };
                        result.putString("title",title);}
                }
            }
        } catch (Exception e) {
            result = new Bundle(); Throwable cause = e.getCause() == null ? e : e.getCause();
            result.putString("error", cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage());
            module.info("Bridge operation " + code + " failed: " + result.getString("error"));
        } finally { Binder.restoreCallingIdentity(identity); }
        reply.writeNoException(); reply.writeBundle(result); return true;
    }
    /** All phases advance on routingWorker. Waiting for players, discovery,
     * profiles or sources never blocks the queue that must process a remote yield. */
    private static final class Claim {
        final BluetoothDevice device;
        final Bundle request;
        final android.media.session.MediaController player;
        final java.util.concurrent.CompletableFuture<Bundle> result;
        final String self;
        final boolean automatic;
        final boolean gameReturn;
        final boolean routeOnly;
        final int audioUid;
        final GameReturnState.Target game;
        final MediaStartMonitor.Start reconnect;
        final long gameReturnId;
        final HandoffState.Ticket ticket;
        PlaybackSessions.Session<android.media.session.MediaController> playbackSession;
        volatile BluetoothSocket socket;
        java.util.List<android.media.session.MediaController> paused=java.util.List.of();
        long before,deadline;
        int phase;
        boolean playing;
        PlaybackPauseGate pauseGate;
        Boolean audioPrepared;
        boolean ownershipRequested,streamRestarted,streaming;
        final AudioRebuildWindow audioWindow=new AudioRebuildWindow();
        Claim(BluetoothDevice device,Bundle request,android.media.session.MediaController player,
              java.util.concurrent.CompletableFuture<Bundle> result,String self,HandoffState.Ticket ticket,GameReturnState.Target game,
              PlaybackSessions.Session<android.media.session.MediaController> playbackSession,
              MediaStartMonitor.Start reconnect){
            this.device=device;this.request=request;this.player=player;this.result=result;this.self=self;this.ticket=ticket;automatic=request.getBoolean("automatic");
            this.playbackSession=playbackSession;
            gameReturn=request.getBoolean("gameReturn");gameReturnId=request.getLong("gameReturnId");
            this.game=game;this.reconnect=reconnect;
            audioUid=game!=null?game.uid():reconnect!=null?reconnect.uid():request.getInt("audioUid",-1);
            routeOnly=reconnect!=null||game!=null||request.getBoolean("audioOnly");
        }
    }
    private java.util.concurrent.CompletableFuture<Bundle> queueRoute(BluetoothDevice device,Bundle request,android.media.session.MediaController player){
        return queueRoute(device,request,player,null);
    }
    private java.util.concurrent.CompletableFuture<Bundle> queueRoute(BluetoothDevice device,Bundle request,android.media.session.MediaController player,GameReturnState.Target foregroundGame){
        return queueRoute(device,request,player,foregroundGame,null);
    }
    private java.util.concurrent.CompletableFuture<Bundle> queueRoute(BluetoothDevice device,Bundle request,android.media.session.MediaController player,GameReturnState.Target foregroundGame,MediaStartMonitor.Start reconnect){
        var result=new java.util.concurrent.CompletableFuture<Bundle>();
        routingWorker.execute(()->{
            if(result.isCancelled())return;
            try{
                if (request.getBoolean("connectOnly")) {
                    recoveryWorker.execute(() -> {
                        try {
                            ensureControl(device, () -> !result.isCancelled(), 7000, true, true);
                            result.complete(status(device.getAddress()));
                        } catch (Exception e) {
                            result.completeExceptionally(e);
                        }
                    });
                    return;
                }
                if(!multiActive())throw new IOException("请先启用 Apple 身份和多设备协同");
                boolean automatic=request.getBoolean("automatic");
                boolean gameReturn=request.getBoolean("gameReturn");
                String address=device.getAddress(),self=automatic?localAddress():null;
                BluetoothSocket expected=sessions.get(address);
                if(automatic&&(outputPending()||!(gameReturn?autoGameReturn():autoMedia())))throw new IOException("自动切换已取消");
                if(automatic&&reconnect==null&&!canAutomaticallySwitch(address,self,expected,gameReturn))
                    throw new IOException("耳机尚未确认空闲，已保留当前音频");
                if(reconnect!=null&&(!playbackStillActive(reconnect)||!AudioLinks.usingBuiltInOutput(context)))
                    throw new IOException("已停止播放或已选择其他音频输出");
                if(gameReturn){
                    GameReturnState state=gameState(device);
                    if(!autoGameReturn()||!state.current(request.getLong("gameReturnId"))||!state.returning()||!gameStillActive(state))throw new IOException("游戏自动返回条件已变化");
                }
                GameReturnState.Target game=gameReturn?gameState(device).target():foregroundGame;
                if(game==null&&!automatic&&!MediaPlayback.playing(context))game=currentGame();
                if(game!=null&&!game.continues(currentGame()))throw new IOException("前台游戏或音轨已变化");
                if(request.getBoolean("audioOnly")&&!audioActive(request.getInt("audioUid",-1)))throw new IOException("发声应用音轨已停止");
                if(game!=null&&autoGameReturn())gameGuard(device).arm(game,SystemClock.elapsedRealtime());
                if(request.containsKey("noticeId")){
                    HandoffNotice state=handoffNotices.get(device.getAddress());
                    HandoffNotice.Event event=state==null?null:state.undoable(request.getLong("noticeId"),SystemClock.elapsedRealtime());
                    if(event==null||!handoff.remoteOwns(device.getAddress()))
                        throw new IOException("音频来源已变化，请重新选择设备");
                    request.putString("target",event.source());request.putBoolean("reverse",true);
                }
                Claim old=claims.get(address);
                if(old==null&&automatic&&reconnect==null&&!gameReturn&&!needsReclaim(device))throw new IOException("耳机已在本机播放");
                if(old!=null){if(automatic&&!old.gameReturn){result.completeExceptionally(new IOException("音频切换正在进行"));return;}old.result.cancel(false);}
                if(!gameReturn){gameState(device).cancel();if(game==null)gameGuard(device).cancel();}
                validationClaims.remove(address);
                Claim claim=new Claim(device,request,player,result,self,handoff.beginClaim(address),game,
                        automatic&&reconnect==null?pausedSessions.capture(address):null,reconnect);
                if(automatic&&reconnect==null){
                    claim.socket=expected;
                    claim.playing=true;
                }
                claims.put(address,claim);
                module.info("Route transaction started: generation="+claim.ticket.generation()+" automatic="+claim.automatic+" gameReturn="+claim.gameReturn+" routeOnly="+claim.routeOnly+" audioUid="+claim.audioUid);
                routingWorker.schedule(()->{if(claims.get(address)==claim)finish(claim,new IOException("音频切换未在期限内完成"));},25,java.util.concurrent.TimeUnit.SECONDS);
                if(automatic&&reconnect==null){
                    // Allow briefly idle sources to settle before pausing a player or claiming ownership.
                    routingWorker.schedule(()->startClaim(claim,expected),gameReturn?0:AUTOMATIC_SETTLE_MS,java.util.concurrent.TimeUnit.MILLISECONDS);
                    return;
                }
                mediaRecoveryWorker.execute(()->{
                    try{ensureControl(device,()->valid(claim),12000,true,false);BluetoothSocket connected=socket(device);
                        long readyBy=SystemClock.elapsedRealtime()+3000;
                        routingWorker.execute(()->startManualClaim(claim,connected,readyBy));
                    }catch(Exception e){routingWorker.execute(()->finish(claim,e));}
                });
            }catch(Exception e){result.completeExceptionally(e);}
        });
        return result;
    }
    private void startClaim(Claim claim,BluetoothSocket socket){
        claim.socket=socket;claim.phase=2;claim.deadline=SystemClock.elapsedRealtime()+3000;
        step(claim);
    }
    private void startManualClaim(Claim claim,BluetoothSocket expected,long deadline){
        String address=claim.device.getAddress();
        if(!valid(claim)){
            finish(claim,new IOException("切换已因连接或播放状态变化取消"));
            return;
        }
        BluetoothSocket ready=sessions.get(address);
        if(ready==expected&&expected.isConnected()){
            claim.playbackSession=pausedSessions.capture(address);
            if(!claim.routeOnly)claim.paused=pausedSessions.paused(claim.playbackSession);
            claim.playing=claim.routeOnly||MediaPlayback.playing(context)||MediaPlayback.resumable(claim.paused);
            startClaim(claim,expected);
            return;
        }
        if(ready!=null||!expected.isConnected()||SystemClock.elapsedRealtime()>=deadline){
            finish(claim,new IOException("控制连接已变化，请重试切换"));
            return;
        }
        routingWorker.schedule(()->startManualClaim(claim,expected,deadline),100,java.util.concurrent.TimeUnit.MILLISECONDS);
    }
    private boolean valid(Claim c){
        String address=c.device.getAddress();
        return !c.result.isDone()&&claims.get(address)==c&&handoff.claiming(c.ticket)&&multiActive()
            &&(!c.automatic||!outputPending()&&(c.gameReturn?autoGameReturn():autoMedia())
                &&(c.reconnect!=null?!remoteCall(c.device):canAutomaticallySwitch(address,c.self,c.socket,c.gameReturn)))
            &&(c.routeOnly||c.playbackSession==null||pausedSessions.current(c.playbackSession))
            &&(!c.gameReturn||gameState(c.device).current(c.gameReturnId))
            &&(!c.routeOnly||routeAudioValid(c))
            &&(c.socket==null||sessions.get(address)==c.socket&&c.socket.isConnected());
    }
    private void later(Claim c){routingWorker.schedule(()->step(c),100,java.util.concurrent.TimeUnit.MILLISECONDS);}
    private void step(Claim c){
        try{
            if(!valid(c))throw new IOException("本次切换已取消或控制连接已变化");
            long now=SystemClock.elapsedRealtime();String address=c.device.getAddress(),self=c.automatic?c.self:localAddress();
            if(c.phase==2){
                if(peerTakingOver(address,self)){if(now>=c.deadline)throw new IOException("另一台设备正在切换音频，请稍后重试");later(c);return;}
                AudioSource source = audioSource(address);
                var records=peerRecords.get(address);
                if(records==null||Routing.localRoleLost(self,records)){
                    if(now>=c.deadline)throw new IOException("耳机尚未确认本机的多设备连接");
                    later(c);return;
                }
                var candidates=Routing.activePeers(self,records);
                if(c.automatic&&c.reconnect==null&&!c.gameReturn&&Routing.locallySelected(self,source.address(),source.type(),records)){
                    handoff.retainLocal(c.ticket);
                    throw new IOException("耳机已选中本机");
                }
                String requested=c.request.getString("target");
                String target=Routing.target(self,requested,source.recognized()?source.address():null,records);
                if(target==null&&now<c.deadline){later(c);return;}
                if(target==null&&!candidates.isEmpty())throw new IOException("多个设备在线，尚未确认当前音频来源");
                if(!c.routeOnly){
                    if(c.pauseGate==null){
                        boolean pauseSent=c.automatic&&target!=null;
                        if(pauseSent){
                            c.paused=pausedSessions.pause(c.playbackSession,
                                    ()->valid(c)?MediaPlayback.pause(context,c.player):java.util.List.of());
                            if(c.paused.isEmpty())throw new IOException("本机播放器已停止或切换");
                        }
                        c.pauseGate=new PlaybackPauseGate(now,pauseSent);
                    }
                    PlaybackPauseGate.Action action=c.pauseGate.check(MediaPlayback.paused(c.paused),now);
                    if(action==PlaybackPauseGate.Action.TIMEOUT)throw new IOException("播放器尚未暂停，已取消接管");
                    if(action==PlaybackPauseGate.Action.PAUSE)mediaAction(c,()->MediaPlayback.pauseAgain(c.paused));
                    if(action!=PlaybackPauseGate.Action.READY){later(c);return;}
                }
                sendFrames(c.device,()->valid(c)&&!peerTakingOver(address,self)
                        &&!Routing.localRoleLost(self,peerRecords.getOrDefault(address,java.util.List.of())),()->{
                    synchronized(controlsLock){c.before=sequence;c.ownershipRequested=true;handoff.arm(c.ticket);}
                },Routing.ownership(true));validated.add(c.socket);
                if(target!=null&&canSendToPeer(address,self,target,c.socket)){
                    boolean reversing=c.request.getBoolean("reverse")&&target.equals(requested);
                    sendFrames(c.device,()->valid(c)&&canSendToPeer(address,self,target,c.socket),
                            Routing.streamingInfo(self,target,c.playing),Routing.showNearby(target),
                            reversing?Routing.reverse(target):Routing.takeOver(target));
                }
                requestState(c.device,500);c.phase=3;c.deadline=now+5000;
                module.info("Route claimed: generation="+c.ticket.generation()+" peer="+(target!=null));
            }
            if(c.phase==3){
                if(now>=c.deadline)throw new IOException("手机音频通道未准备就绪");
                AudioLinks.prepare(context,c.device,()->valid(c)).whenComplete((ready,error)->routingWorker.execute(()->{
                    if(error!=null||!java.util.Objects.equals(c.audioPrepared,ready))module.info("Route audio prepared: generation="+c.ticket.generation()+" ready="+ready+" error="+(error==null?"none":error.getClass().getSimpleName()));
                    c.audioPrepared=ready;
                    if(error!=null){finish(c,new IOException("系统音频路由失败",error));return;}
                    if(!valid(c)){finish(c,new IOException("音频切换已取消"));return;}
                    if(Boolean.TRUE.equals(ready)){c.phase=4;c.deadline=SystemClock.elapsedRealtime()+4000;}
                    later(c);
                }));return;
            }
            Control owner;
            AudioSource source;
            synchronized (controlsLock) {
                owner = states.getOrDefault(address, Map.of()).get(6);
                source = audioSource(address);
            }
            long ownerSequence = owner == null ? 0 : owner.received;
            int owns = owner == null ? -1 : owner.value[0];
            boolean local = self.equals(source.address());
            if(c.phase==4){
                if(!source.recognized() || !HandoffConfirmation.selected(c.before,ownerSequence,owns,source.sequence(),local)){
                    if(now>=c.deadline)throw new IOException("耳机尚未选中手机音频，保持暂停");later(c);return;
                }
                if(c.playing&&!c.routeOnly){
                    mediaAction(c,()->{
                        int resumed=MediaPlayback.resume(c.paused);
                        module.info("Resumed selected local player: count="+resumed+" generation="+c.ticket.generation());
                    });
                }
                c.phase=5;c.deadline=now+4000;
            }
            if(c.phase==5){
                if(c.routeOnly&&!c.streaming){
                    if(now>=c.deadline)throw new IOException("蓝牙尚未恢复实际音频传输");
                    AudioLinks.streaming(context,c.device,()->valid(c)).whenComplete((playing,error)->routingWorker.execute(()->{
                        if(!valid(c)){finish(c,new IOException("音频切换已取消"));return;}
                        if(error!=null){finish(c,new IOException("无法确认蓝牙音频传输",error));return;}
                        if(Boolean.TRUE.equals(playing)){c.streaming=true;module.info("Live audio A2DP streaming confirmed: uid="+c.audioUid);later(c);return;}
                        if(!c.streamRestarted){
                            c.streamRestarted=true;module.info("Restarting suspended A2DP transport without media commands: uid="+c.audioUid);
                            AudioLinks.restartStream(context,()->valid(c)).whenComplete((unused,restartError)->routingWorker.execute(()->{
                                if(restartError!=null)finish(c,new IOException("蓝牙传输恢复失败",restartError));else later(c);
                            }));
                        }else later(c);
                    }));return;
                }
                boolean confirmed=source.recognized() && (c.routeOnly
                        ?HandoffConfirmation.gameRoute(c.before,ownerSequence,owns,source.sequence(),local,source.type(),Boolean.TRUE.equals(c.audioPrepared)&&c.streaming,routeAudioActive(c))
                        :HandoffConfirmation.confirmed(c.before,ownerSequence,owns,source.sequence(),local,source.type(),c.playing));
                if(confirmed){finish(c,null);return;}
                if(now>=c.deadline)throw new IOException("耳机未确认手机媒体来源，保持暂停");
                later(c);
            }
        }catch(Exception e){module.error("Route phase failed: phase="+c.phase,e);finish(c,e);}
        catch(LinkageError e){module.error("Route runtime API unavailable: phase="+c.phase,e);finish(c,new IOException("系统音频接口不可用",e));}
    }
    private void mediaAction(Claim c,Runnable action)throws IOException{
        if(!pausedSessions.runIfCurrent(c.playbackSession,()->valid(c),action))
            throw new IOException("耳机会话已变化，已取消媒体操作");
    }
    private void finish(Claim c,Exception error){
        boolean success=error==null&&valid(c);
        if(!claims.remove(c.device.getAddress(),c))return;
        module.info("Route completion: generation="+c.ticket.generation()+" phase="+c.phase+" playback="+c.playing+" error="+(error==null?"none":error.getMessage()));
        String address=c.device.getAddress();
        if(c.game!=null)gameGuard(c.device).settle(SystemClock.elapsedRealtime());
        if(success&&c.game!=null)gameState(c.device).selectedLocalGame();
        if(c.gameReturn)gameState(c.device).finish(c.gameReturnId,success);
        HandoffState.Ticket remote=handoff.finishClaim(c.ticket,success);
        if(success){mediaReported.put(address,c.playing);pausedSessions.clear(c.playbackSession);routeNotices.remove(address);
            routingWorker.execute(()->restoreStem(c.device,c.socket));
            HandoffNotice notice=handoffNotices.computeIfAbsent(address,k->new HandoffNotice());
            queueHandoffNotice(c.device,notice.selectedLocal(audioSource(address).address(),SystemClock.elapsedRealtime()));
            module.info((c.routeOnly?"Local live audio route confirmed: generation=":"Local MEDIA reclaim confirmed: generation=")+c.ticket.generation());Bundle result=status(address);result.putBoolean("routeConfirmed",true);result.putBoolean("audioReady",true);result.putBoolean("audioStreaming",c.streaming);result.putBoolean("routeOnly",c.routeOnly);c.result.complete(result);
        }else{
            if(error==null)error=new IOException("音频切换已取消");
            c.result.completeExceptionally(error);
            if(remote!=null&&c.ownershipRequested&&c.playbackSession!=null&&pausedSessions.current(c.playbackSession))yieldAudio(c.device,remote,"切换未完成，音频已让回另一台设备",false);
            else if(c.socket!=null&&sessions.get(address)==c.socket&&c.playbackSession!=null&&pausedSessions.current(c.playbackSession)&&!handoff.claiming(address)&&!handoff.remoteOwns(address)){
                // Playback callbacks during a claim are suppressed. Publish the
                // final paused state without releasing the retained local route.
                mediaReported.remove(address);publishMediaState(c.device);
                routingWorker.execute(()->restoreStem(c.device,c.socket));
                module.info("Route ended without yielding; current device retained");
            }
            module.info("Route transaction ended: generation="+c.ticket.generation()+" reason="+error.getMessage());
        }
    }
    private boolean mayControl(Context context, int uid) {
        if (uid == module.getModuleApplicationInfo().uid) return true;
        return isSystemPackageUid(context, "com.heytap.mydevices", uid);
    }
    private static boolean isSystemPackageUid(Context context, String packageName, int uid) {
        try {
            var app = context.getPackageManager().getApplicationInfo(packageName, 0);
            return app.uid == uid && (app.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Exception e) { return false; }
    }
}
