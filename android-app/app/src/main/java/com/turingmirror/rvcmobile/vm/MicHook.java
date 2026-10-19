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
                    Pipe pipe = new Pipe(info.getString("socket"));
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
                    int offset = target instanceof ByteBuffer ? 0 : (Integer) p.args[1];
                    int count = (Integer) p.args[target instanceof ByteBuffer ? 1 : 2];
                    int width = target instanceof short[] ? 2 : target instanceof float[] ? 4
                        : encoding == AudioFormat.ENCODING_PCM_FLOAT ? 4 : encoding == AudioFormat.ENCODING_PCM_8BIT ? 1 : 2;
                    int samples = target instanceof byte[] || target instanceof ByteBuffer ? count/width : count;
                    int frames = samples/channels;
                    if (frames <= 0 || frames > 48000) { p.setResult(AudioRecord.ERROR_BAD_VALUE); return; }
                    byte[] bytes = pipe.read(frames, record.getSampleRate(), channels);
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
                        out.position(offset);
                        for (int i=0; i<frames*channels; i++) {
                            short s = pcm.getShort();
                            if (width == 4) out.putFloat(s/32768f);
                            else if (width == 1) out.put((byte)((s>>8)+128));
                            else out.putShort(s);
                        }
                        p.setResult(frames*channels*width);
                    }
                } catch (Throwable e) { p.setResult(AudioRecord.ERROR_DEAD_OBJECT); }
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
        final DataInputStream input;
        final DataOutputStream output;
        long next = System.nanoTime();
        Pipe(String name) throws Exception {
            socket.connect(new LocalSocketAddress(name, LocalSocketAddress.Namespace.ABSTRACT));
            socket.setSoTimeout(2000);
            input = new DataInputStream(socket.getInputStream()); output = new DataOutputStream(socket.getOutputStream());
        }
        synchronized byte[] read(int frames, int rate, int channels) throws Exception {
            output.writeInt(frames); output.writeInt(rate); output.writeInt(channels); output.flush();
            byte[] data = new byte[frames*channels*2]; input.readFully(data);
            next = Math.max(next + frames*1000000000L/rate, System.nanoTime());
            long wait = next-System.nanoTime();
            if (wait>0) java.util.concurrent.locks.LockSupport.parkNanos(wait);
            return data;
        }
        void close() { try { socket.close(); } catch (Exception ignored) { } }
    }
}
