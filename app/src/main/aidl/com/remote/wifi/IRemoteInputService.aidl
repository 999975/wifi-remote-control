package com.remote.wifi;

interface IRemoteInputService {
    void destroy() = 16777114;
    String ping();
    String tap(int x, int y);
    String swipe(int x1, int y1, int x2, int y2, int durationMs);
    String key(int keyCode);
}