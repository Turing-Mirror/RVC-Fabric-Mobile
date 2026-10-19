package com.turingmirror.rvcmobile.vm;
interface IShellAudio {
    String startAudio(in int[] presets);
    oneway void offer(in byte[] pcm);
    void stopAudio();
    void destroy();
}
