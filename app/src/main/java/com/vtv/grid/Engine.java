package com.vtv.grid;

/** "Khuôn chung" của một bộ phát, để MainActivity gọi bộ phát cũ hay mới đều giống nhau. */
interface Engine {
    void play(String url, int maxHeight, String quality, String optsJson);

    void setQuality(String quality, int maxHeight);

    void stop();

    void pause();

    void resume();

    void release();

    void markClean();
}
