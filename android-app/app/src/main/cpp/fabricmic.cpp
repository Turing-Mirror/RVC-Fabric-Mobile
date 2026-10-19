#include <aaudio/AAudio.h>
#include <jni.h>
#include <dlfcn.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#include <arpa/inet.h>
#include <atomic>
#include <cstring>
#include <cstddef>
#include <mutex>
#include <unordered_map>
#include <memory>
#include <vector>

using Hook = int(*)(void*,void*,void**);
struct NativeAPI { uint32_t version; Hook hook_func; int(*unhook_func)(void*); };
using Loaded = void(*)(const char*,void*);
static Hook hook = nullptr;
static std::atomic<bool> enabled{false};

struct Pipe {
    int fd = -1;
    ~Pipe() { if(fd>=0) close(fd); }
    bool exact(void *data, size_t bytes, bool write) {
        auto *p=static_cast<char*>(data);
        while(bytes) {
            ssize_t n=write ? send(fd,p,bytes,MSG_NOSIGNAL) : recv(fd,p,bytes,0);
            if(n<=0) { close(fd); fd=-1; return false; }
            bytes-=n; p+=n;
        }
        return true;
    }
    bool read(void *data, int frames, int rate, int channels, int format) {
        if(frames<=0 || frames>48000 || rate<8000 || rate>192000 || channels<1 || channels>2) return false;
        if(fd<0) {
            fd=socket(AF_UNIX, SOCK_STREAM|SOCK_CLOEXEC, 0);
            if(fd<0) return false;
            sockaddr_un address{}; address.sun_family=AF_UNIX;
            const char *name="rvc-fabric-mobile-pcm-v1";
            memcpy(address.sun_path+1,name,strlen(name));
            timeval timeout{1,0};
            setsockopt(fd,SOL_SOCKET,SO_RCVTIMEO,&timeout,sizeof(timeout));
            setsockopt(fd,SOL_SOCKET,SO_SNDTIMEO,&timeout,sizeof(timeout));
            if(connect(fd,reinterpret_cast<sockaddr*>(&address),offsetof(sockaddr_un,sun_path)+1+strlen(name))<0) {
                close(fd); fd=-1; return false;
            }
        }
        uint32_t request[]{htonl(frames),htonl(rate),htonl(channels)};
        std::vector<int16_t> pcm(frames*channels);
        if(!exact(request,sizeof(request),true) || !exact(pcm.data(),pcm.size()*2,false)) return false;
        if(format==AAUDIO_FORMAT_PCM_FLOAT) {
            auto *out=static_cast<float*>(data);
            for(size_t i=0;i<pcm.size();i++) out[i]=pcm[i]/32768.f;
        } else if(format==AAUDIO_FORMAT_PCM_I16) memcpy(data,pcm.data(),pcm.size()*2);
        else return false;
        return true;
    }
};

// C AAudio API: synchronous reads and callback-based game audio.
using Read = aaudio_result_t(*)(AAudioStream*,void*,int32_t,int64_t);
using SetCallback = void(*)(AAudioStreamBuilder*,AAudioStream_dataCallback,void*);
using Open = aaudio_result_t(*)(AAudioStreamBuilder*,AAudioStream**);
using Close = aaudio_result_t(*)(AAudioStream*);
static Read original_read=nullptr;
static SetCallback original_callback=nullptr;
static Open original_open=nullptr;
static Close original_close=nullptr;
static int32_t(*rate_of)(AAudioStream*)=nullptr;
static int32_t(*channels_of)(AAudioStream*)=nullptr;
static aaudio_format_t(*format_of)(AAudioStream*)=nullptr;
static aaudio_direction_t(*direction_of)(AAudioStream*)=nullptr;
struct Callback {
    AAudioStream_dataCallback fn; void *user; Pipe pipe; std::mutex mutex;
    Callback(AAudioStream_dataCallback f,void *u):fn(f),user(u){}
};
static std::mutex callbacks_mutex;
static std::unordered_map<AAudioStreamBuilder*,std::shared_ptr<Callback>> builders;
static std::unordered_map<AAudioStream*,std::shared_ptr<Callback>> streams;

static aaudio_data_callback_result_t callback(AAudioStream *stream,void *user,void *audio,int32_t frames) {
    auto *c=static_cast<Callback*>(user);
    if(enabled && direction_of(stream)==AAUDIO_DIRECTION_INPUT) {
        std::lock_guard<std::mutex> guard(c->mutex);
        if(!c->pipe.read(audio,frames,rate_of(stream),channels_of(stream),format_of(stream)))
            memset(audio,0,frames*channels_of(stream)*(format_of(stream)==AAUDIO_FORMAT_PCM_FLOAT?4:2));
    }
    return c->fn(stream,c->user,audio,frames);
}
static void set_callback(AAudioStreamBuilder *builder,AAudioStream_dataCallback fn,void *user) {
    std::lock_guard<std::mutex> guard(callbacks_mutex);
    if(!fn) { original_callback(builder,fn,user); builders.erase(builder); return; }
    auto c=std::make_shared<Callback>(fn,user); builders[builder]=c;
    original_callback(builder,callback,c.get());
}
static aaudio_result_t open_stream(AAudioStreamBuilder *builder,AAudioStream **stream) {
    auto result=original_open(builder,stream);
    if(result==AAUDIO_OK) {
        std::lock_guard<std::mutex> guard(callbacks_mutex);
        auto it=builders.find(builder);
        if(it!=builders.end()) streams[*stream]=it->second;
    }
    return result;
}
static aaudio_result_t close_stream(AAudioStream *stream) {
    auto result=original_close(stream);
    if(result==AAUDIO_OK) { std::lock_guard<std::mutex> guard(callbacks_mutex); streams.erase(stream); }
    return result;
}
static aaudio_result_t read_stream(AAudioStream *stream,void *audio,int32_t frames,int64_t timeout) {
    // Original controls callback state and pacing; replace input samples only.
    auto count=original_read(stream,audio,frames,timeout);
    if(count>0 && enabled && direction_of(stream)==AAUDIO_DIRECTION_INPUT) {
        thread_local Pipe pipe;
        if(!pipe.read(audio,count,rate_of(stream),channels_of(stream),format_of(stream)))
            memset(audio,0,count*channels_of(stream)*(format_of(stream)==AAUDIO_FORMAT_PCM_FLOAT?4:2));
    }
    return count;
}

static bool installed=false;
static void loaded(const char *name,void *handle) {
    if(installed || !hook || !strstr(name,"libaaudio.so")) return;
    rate_of=reinterpret_cast<decltype(rate_of)>(dlsym(handle,"AAudioStream_getSampleRate"));
    channels_of=reinterpret_cast<decltype(channels_of)>(dlsym(handle,"AAudioStream_getChannelCount"));
    format_of=reinterpret_cast<decltype(format_of)>(dlsym(handle,"AAudioStream_getFormat"));
    direction_of=reinterpret_cast<decltype(direction_of)>(dlsym(handle,"AAudioStream_getDirection"));
    if(!rate_of || !channels_of || !format_of || !direction_of) return;
    auto install=[handle](const char *symbol,void *replacement,void **backup) {
        void *p=dlsym(handle,symbol); if(p) hook(p,replacement,backup);
    };
    install("AAudioStream_read",reinterpret_cast<void*>(read_stream),reinterpret_cast<void**>(&original_read));
    install("AAudioStreamBuilder_setDataCallback",reinterpret_cast<void*>(set_callback),reinterpret_cast<void**>(&original_callback));
    install("AAudioStreamBuilder_openStream",reinterpret_cast<void*>(open_stream),reinterpret_cast<void**>(&original_open));
    install("AAudioStream_close",reinterpret_cast<void*>(close_stream),reinterpret_cast<void**>(&original_close));
    installed=original_read && original_callback && original_open && original_close;
}
extern "C" __attribute__((visibility("default"),used)) Loaded native_init(const NativeAPI *api) {
    hook=api->hook_func;
    void *handle=dlopen("libaaudio.so",RTLD_NOW);
    if(handle) loaded("libaaudio.so",handle);
    return loaded;
}
extern "C" JNIEXPORT void JNICALL Java_com_turingmirror_rvcmobile_vm_MicHook_configureNative(JNIEnv*,jclass,jboolean on) { enabled=on; }
