package com.remote.wifi;

interface IRemoteInputService {
    String ping();
    String tap(int x, int y);
    String swipe(int x1, int y1, int x2, int y2, int durationMs);
    String key(int keyCode);
    String touchDown(int x, int y);
    String touchMove(int x, int y);
    String touchUp(int x, int y);
    String touchCancel(int x, int y);
}