package com.dexadvanced.gamemapper;

oneway interface IGameMapperCallback {
    void onSessionStateChanged(String statusJson);
}
