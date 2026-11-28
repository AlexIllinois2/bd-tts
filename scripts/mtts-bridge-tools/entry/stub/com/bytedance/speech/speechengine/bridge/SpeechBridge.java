package com.bytedance.speech.speechengine.bridge;
import android.content.res.AssetManager;
public interface SpeechBridge {
    long createEngineToNative(SpeechBridgeCallback cb);
    void destroyEngineToNative(long h);
    int initEngineToNative(long h, AssetManager am);
    int sendDirectiveToNative(long h, int type, String data);
    void setOptionStringToNative(long h, String k, String v);
    void setOptionIntToNative(long h, String k, int v);
    void setOptionBooleanToNative(long h, String k, boolean v);
    String getVersionToNative();
}
