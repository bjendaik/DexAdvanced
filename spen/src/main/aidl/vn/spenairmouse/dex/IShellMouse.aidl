package vn.spenairmouse.dex;

interface IShellMouse {
    int uid() = 0;
    String openDevice(String backend, String name) = 1;
    String route(int displayId) = 2;
    String report(int x, int y, int wheel, int buttons) = 3;
    void closeDevice() = 4;
    String launchPenHost(String token) = 6;
    int readSpenBattery() = 7;
    String probeSpenBattery() = 8;
    void destroy() = 16777114;
}
