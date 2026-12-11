package io.github.xiaolong125.lethe;

interface IUninstallService {
    int getUid() = 0;
    String uninstall(String packageName, int userId) = 1;
    String restore(String packageName, int userId) = 2;
    String listUsers() = 3;
    String listPackages(int userId) = 4;
    String getPackage(String packageName, int userId) = 5;
    // Shizuku reserves this transaction code for UserService teardown.
    void destroy() = 16777114;
}
