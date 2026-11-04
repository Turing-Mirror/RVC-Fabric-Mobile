package com.turingmirror.rvcmobile.vm;

import android.app.AndroidAppHelper;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.app.Application;
import android.content.Context;
import java.io.File;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.os.Bundle;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.WeakHashMap;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/** Runs only in the user-selected LSPosed scope. No system-wide hooks. */
public final class MicHook implements IXposedHookLoadPackage, IXposedHookZygoteInit {
    private static String modulePath;
    @Override public void initZygote(StartupParam startup) { modulePath = startup.modulePath; }
    public static native void configureNative(boolean enabled);
    private final WeakHashMap<AudioRecord, Pipe> pipes = new WeakHashMap<>();
    @Override public void handleLoadPackage(XC_LoadPackage.LoadPackageParam param) {
        if (param.packageName.equals("com.turingmirror.rvcmobile") || param.packageName.equals("android")) return;
        XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam p) {
                try {
                    Context context = (Context)p.args[0];
                    Bundle info = context.getContentResolver().call(Uri.parse("content://com.turingmirror.rvcmobile.module"), "session", null, null);
                    if (info == null || !info.getBoolean("enabled")) return;
                    String arch = android.os.Process.is64Bit()
                        ? (android.os.Build.SUPPORTED_64_BIT_ABIS[0].startsWith("arm") ? "arm64" : "x86_64")
                        : "arm";
                    File dir = new File(new File(modulePath).getParentFile(), "lib/" + arch);
                    System.load(new File(dir, "libfabricmic.so").getAbsolutePath());
                    configureNative(true);
                } catch (Throwable e) { XposedBridge.log("RVC Fabric native: " + e); }
            }
        });
        XposedBridge.hookAllMethods(AudioRecord.class, "startRecording", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                try {
                    Bundle info = AndroidAppHelper.currentApplication().getContentResolver().call(
                        Uri.parse("content://com.turingmirror.rvcmobile.module"), "session", null, null);
                    if (info == null || !info.getBoolean("enabled")) return;
                    AudioRecord record = (AudioRecord) p.thisObject;
                    if (record.getState() != AudioRecord.STATE_INITIALIZED || record.getChannelCount() < 1 || record.getChannelCount() > 2) return;
                    int format = record.getAudioFormat();
                    if (format != AudioFormat.ENCODING_PCM_16BIT && format != AudioFormat.ENCODING_PCM_FLOAT && format != AudioFormat.ENCODING_PCM_8BIT) return;
                    synchronized (pipes) {
                        if (pipes.containsKey(record)) { p.setResult(null); return; }
                    }
                    Pipe pipe = new Pipe(info.getString("socket"), record.getSampleRate(), record.getChannelCount());
                    synchronized (pipes) { Pipe old = pipes.put(record, pipe); if (old != null) old.close(); }
                    XposedHelpers.setIntField(record, "mRecordingState", AudioRecord.RECORDSTATE_RECORDING);
                    p.setResult(null);
                } catch (Throwable e) { XposedBridge.log("RVC Fabric: " + e); }
            }
        });
        XposedBridge.hookAllMethods(AudioRecord.class, "read", new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                AudioRecord record = (AudioRecord) p.thisObject;
                Pipe pipe;
                synchronized (pipes) { pipe = pipes.get(record); }
                if (pipe == null) return;
                try {
                    int channels = record.getChannelCount();
                    int encoding = record.getAudioFormat();
                    Object target = p.args[0];
                    if (target == null) { p.setResult(AudioRecord.ERROR_BAD_VALUE); return; }
                    if (target instanceof float[] && encoding != AudioFormat.ENCODING_PCM_FLOAT
                        || target instanceof short[] && encoding == AudioFormat.ENCODING_PCM_FLOAT) {
                        p.setResult(AudioRecord.ERROR_INVALID_OPERATION); return;
                    }
                    int offset = target instanceof ByteBuffer ? 0 : (Integer) p.args[1];
                    int count = (Integer) p.args[target instanceof ByteBuffer ? 1 : 2];
                    int modeIndex = target instanceof ByteBuffer ? 2 : 3;
                    int mode = p.args.length > modeIndex ? (Integer)p.args[modeIndex] : AudioRecord.READ_BLOCKING;
                    if (mode != AudioRecord.READ_BLOCKING && mode != AudioRecord.READ_NON_BLOCKING) { p.setResult(AudioRecord.ERROR_BAD_VALUE); return; }
                    if (offset < 0 || count < 0) { p.setResult(AudioRecord.ERROR_BAD_VALUE); return; }
                    int capacity = target instanceof ByteBuffer ? ((ByteBuffer)target).capacity() : java.lang.reflect.Array.getLength(target);
                    if (target instanceof ByteBuffer && !((ByteBuffer)target).isDirect()) { p.setResult(0); return; }
                    if (!(target instanceof ByteBuffer) && count > capacity-offset) { p.setResult(AudioRecord.ERROR_BAD_VALUE); return; }
                    if (target instanceof ByteBuffer) count = Math.min(count, capacity);
                    int width = target instanceof short[] ? 2 : target instanceof float[] ? 4
                        : encoding == AudioFormat.ENCODING_PCM_FLOAT ? 4 : encoding == AudioFormat.ENCODING_PCM_8BIT ? 1 : 2;
                    int samples = target instanceof byte[] || target instanceof ByteBuffer ? count/width : count;
                    int frames = samples/channels;
                    if (frames == 0) { p.setResult(0); return; }
                    byte[] bytes = pipe.read(Math.min(frames, 48000), mode == AudioRecord.READ_BLOCKING);
                    frames = bytes.length / (channels*2);
                    ByteBuffer pcm = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
                    if (target instanceof short[]) {
                        short[] out = (short[]) target;
                        for (int i=0; i<frames*channels; i++) out[offset+i] = pcm.getShort();
                        p.setResult(frames*channels);
                    } else if (target instanceof float[]) {
                        float[] out = (float[]) target;
                        for (int i=0; i<frames*channels; i++) out[offset+i] = pcm.getShort()/32768f;
                        p.setResult(frames*channels);
                    } else {
                        ByteBuffer out = target instanceof ByteBuffer ? ((ByteBuffer)target).duplicate().order(ByteOrder.LITTLE_ENDIAN)
                            : ByteBuffer.wrap((byte[])target).order(ByteOrder.LITTLE_ENDIAN);
                        out.clear();
                        out.position(offset);
                        for (int i=0; i<frames*channels; i++) {
                            short s = pcm.getShort();
                            if (width == 4) out.putFloat(s/32768f);
                            else if (width == 1) out.put((byte)((s>>8)+128));
                            else out.putShort(s);
                        }
                        p.setResult(frames*channels*width);
                    }
                } catch (Throwable e) {
                    pipe.close();
                    synchronized (pipes) { pipes.remove(record); }
                    p.setResult(AudioRecord.ERROR_DEAD_OBJECT);
                }
            }
        });
        XC_MethodHook stop = new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam p) {
                Pipe pipe;
                synchronized (pipes) { pipe = pipes.remove((AudioRecord)p.thisObject); }
                if (pipe != null) {
                    pipe.close();
                    XposedHelpers.setIntField(p.thisObject, "mRecordingState", AudioRecord.RECORDSTATE_STOPPED);
                    if (p.method.getName().equals("stop")) p.setResult(null);
                }
            }
        };
        XposedBridge.hookAllMethods(AudioRecord.class, "stop", stop);
        XposedBridge.hookAllMethods(AudioRecord.class, "release", stop);
    }
    private static final class Pipe {
        final LocalSocket socket = new LocalSocket();
        final java.util.concurrent.ArrayBlockingQueue<byte[]> queue = new java.util.concurrent.ArrayBlockingQueue<>(100);
        final int rate, channels;
        final Thread worker;
        volatile boolean active = true;
        byte[] chunk = new byte[0];
        int position;
        long next = System.nanoTime();
        Pipe(String name, int rate, int channels) throws Exception {
            this.rate=rate; this.channels=channels;
            socket.connect(new LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(2000);
            DataInputStream input = new DataInputStream(socket.getInputStream());
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            worker = new Thread(() -> {
                try {
                    int frames = rate/50;
                    while (active) {
                        if (queue.size() >= 5) { Thread.sleep(2); continue; }
                        output.writeInt(frames); output.writeInt(rate); output.writeInt(channels); output.flush();
                        byte[] data = new byte[frames*channels*2]; input.readFully(data);
                        queue.put(data);
                    }
                } catch (Exception ignored) { active=false; }
                finally { try { socket.close(); } catch (Exception ignored) { } }
            }, "fabric-mic-input");
            worker.start();
        }
        synchronized byte[] read(int frames, boolean blocking) throws Exception {
            byte[] data = new byte[frames*channels*2];
            int copied=0;
            while (copied<data.length) {
                if (position==chunk.length) {
                    byte[] value=blocking ? queue.poll(2,java.util.concurrent.TimeUnit.SECONDS) : queue.poll();
                    if (value==null) {
                        if (!active) throw new java.io.IOException("microphone_disconnected");
                        break;
                    }
                    chunk=value; position=0;
                }
                int count=Math.min(data.length-copied,chunk.length-position);
                System.arraycopy(chunk,position,data,copied,count);
                position+=count; copied+=count;
            }
            if (blocking) {
                next = Math.max(next + copied/(channels*2)*1000000000L/rate, System.nanoTime());
                long wait=next-System.nanoTime();
                if(wait>0) java.util.concurrent.locks.LockSupport.parkNanos(wait);
            }
            return copied==data.length ? data : java.util.Arrays.copyOf(data,copied);
        }
        void close() { active=false; worker.interrupt(); try { socket.close(); } catch (Exception ignored) { } }
    }
}
