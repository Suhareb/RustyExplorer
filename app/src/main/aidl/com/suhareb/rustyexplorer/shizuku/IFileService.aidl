package com.suhareb.rustyexplorer.shizuku;

import android.os.ParcelFileDescriptor;

/**
 * File service that runs inside Shizuku's privileged process. Every String result starts with
 * "OK\t" (followed by the payload) or "ERR\t" (followed by a message).
 */
interface IFileService {
    void destroy() = 16777114;
    String info() = 1;
    String list(String path) = 2;
    String startOp(int kind, String sources, String destDir, int conflict) = 3;
    String pollOp(long id) = 4;
    void cancel(long id) = 5;
    void release(long id) = 6;
    String rename(String path, String newName) = 7;
    String createFolder(String parent, String name) = 8;
    ParcelFileDescriptor openRead(String path) = 9;
}
