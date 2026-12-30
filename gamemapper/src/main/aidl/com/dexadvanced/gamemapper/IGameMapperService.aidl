package com.dexadvanced.gamemapper;

import android.os.IBinder;
import com.dexadvanced.gamemapper.IGameMapperCallback;

interface IGameMapperService {
    String probeCapabilities(int targetDisplayId);
    String listLaunchableApps();
    byte[] loadAppIconPng(String packageName, String className, int sizePx);
    String listDisplays();
    String resolveGameBounds(String packageName, int targetDisplayId);
    String launchOrActivateGame(String packageName, String className, int targetDisplayId);

    String startSession(String sessionConfigJson, IBinder clientToken, IGameMapperCallback callback);
    String updateSessionConfig(String sessionConfigJson);
    void setEditingPaused(boolean paused);
    void releaseCursorManual();
    void stopSession(String reason);
    String getSessionDiagnostics();
    void destroy();
}
