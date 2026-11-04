#include "../android-app/app/src/main/cpp/pcm_ring.h"
#include <cassert>
#include <thread>
#include <iostream>

int main() {
    PcmRing ring(4);
    int16_t input[]{1,2,3,4,5}, output[6];
    assert(ring.push(input,5)==4);
    ring.read(output,2,1); assert(output[0]==1 && output[1]==2);
    assert(ring.push(input,3)==2);
    ring.read(output,6,1);
    assert(output[0]==3 && output[1]==4 && output[2]==1 && output[3]==2 && output[4]==0 && output[5]==0);
    PcmRing stress(1024);
    constexpr int count=2000000;
    std::thread producer([&]{
        for(int i=0;i<count;) { int16_t value=i%30000; if(stress.push(&value,1)) ++i; }
    });
    for(int i=0;i<count;) {
        if(stress.available()) {
            stress.read(output,1,1); assert(output[0]==i%30000); ++i;
        }
    }
    producer.join();
    float f[2]; stress.read(f,2,1.0f/32768); assert(f[0]==0 && f[1]==0);
    std::cout << "PCM_RING_OK 2000000 ordered samples, wraparound, overflow, underflow\n";
}
