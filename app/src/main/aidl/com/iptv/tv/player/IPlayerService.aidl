package com.iptv.tv.player;

import android.view.Surface;
import com.iptv.tv.data.AudioSettings;
import com.iptv.tv.data.PictureSettings;
import com.iptv.tv.player.IPlayerCallback;
import com.iptv.tv.player.StreamInfo;

/**
 * 播放器进程（:player）对外接口：主进程通过它控制 mpv。
 * 所有调用都在 :player 进程的 Binder 线程上执行，mpv 调用本身是线程安全的。
 * Surface 是 Parcelable，可跨进程传递。
 */
interface IPlayerService {
    /** 加载并播放一个地址（换台）。 */
    void load(String url);
    /** 继续播放（取消暂停）。 */
    void play();
    /** 暂停。 */
    void pause();
    /** 时移：按绝对时间跳（单位毫秒）。 */
    void seekTo(long positionMs);
    /** 画面比例：传 AspectMode.name。 */
    void setAspect(String mode);
    /** 画质增强设置。 */
    void applyPictureSettings(in PictureSettings settings);
    /** 音效设置。 */
    void applyAudioSettings(in AudioSettings settings);
    /** 按住对比：true 显示原片，false 恢复增强。 */
    void setCompareOriginal(boolean showOriginal);
    /** 画质诊断文本（面板显示用）。 */
    String pictureDiagnostics();
    /** 当前播放信息（主进程每秒轮询一次）；没在播返回 null。 */
    StreamInfo getStreamInfo();
    /** 把主进程 SurfaceView 的 Surface 交给 mpv 渲染。 */
    void attachSurface(in Surface surface);
    /** Surface 销毁时调用，mpv 停止渲染。 */
    void detachSurface();
    /** Surface 尺寸变化时调用（横竖屏/窗口大小变化）。 */
    void surfaceChanged(int width, int height);
    /** 软重建：丢掉当前 mpv 实例、建个新的、重新挂 Surface（不重启进程）。 */
    void restartPlayer();
    /** 注册错误回调（播放器报错/卡死时推给主进程）。 */
    void registerCallback(IPlayerCallback cb);
    /** 注销错误回调。 */
    void unregisterCallback(IPlayerCallback cb);
}
