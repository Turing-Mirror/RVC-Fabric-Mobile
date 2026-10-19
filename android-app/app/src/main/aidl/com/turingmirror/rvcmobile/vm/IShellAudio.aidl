package com.turingmirror.rvcmobile.vm;
interface IShellAudio {
    String startAudio(in int[] presets) = 1;
    oneway void offer(in byte[] pcm) = 2;
    void stopAudio() = 3;
    void destroy() = 16777114;
}
