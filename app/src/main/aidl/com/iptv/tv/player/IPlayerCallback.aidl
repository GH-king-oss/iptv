package com.iptv.tv.player;

/**
 * 播放器进程推给主进程的回调。oneway：服务方不等待主进程处理完，
 * 避免播放器线程被主进程卡住。
 */
oneway interface IPlayerCallback {
    /** mpv 报错/卡死/断流（Controller 走重连/换线/重建）。 */
    void onError(String msg);
}
