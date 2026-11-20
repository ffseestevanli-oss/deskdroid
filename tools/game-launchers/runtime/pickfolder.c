/*
 * pickfolder.exe: Windows' own folder picker and message boxes, for
 * DeskDroid's game launchers (game-x86.sh). The desktop has no kdialog or
 * zenity for x86 programs, but every Wine prefix has the common dialogs.
 *
 *   pickfolder.exe pick <title> <out file> [<text first>]
 *        the chosen folder, in UTF-8, into <out file> (a Windows path);
 *        nothing when cancelled. <text first>: a message box before it
 *   pickfolder.exe tell <title> <text>    a message box with OK
 *   pickfolder.exe ask <title> <text>     OK/Cancel, exit 0 for OK
 *
 * game-x86.sh runs it in a Wine desktop window (explorer /desktop=...):
 * without one, Wine's shell views come up empty or crash in a new prefix
 * when no desktop process is up yet. A program started that way has no
 * stdout, hence the file. Built by tools/game-launchers/build.sh with
 * x86_64-w64-mingw32-gcc -municode -mwindows (no console window).
 */
#ifndef UNICODE
#define UNICODE
#endif
#ifndef _UNICODE
#define _UNICODE
#endif
#define COBJMACROS
#include <windows.h>
#include <shobjidl.h>
#include <shlobj.h>
#include <stdio.h>

static int out_utf8(const wchar_t *w, const wchar_t *file) {
    char buf[4 * MAX_PATH];
    int n = WideCharToMultiByte(CP_UTF8, 0, w, -1, buf, sizeof buf, NULL, NULL);
    if (n <= 1) return 1;
    FILE *f = _wfopen(file, L"wb");
    if (!f) return 1;
    fwrite(buf, 1, n - 1, f);
    fputc('\n', f);
    return fclose(f) == 0 ? 0 : 1;
}

int wmain(int argc, wchar_t **argv) {
    if (argc < 3) {
        fputs("usage: pickfolder.exe pick TITLE | tell TITLE TEXT | ask TITLE TEXT\n", stderr);
        return 2;
    }
    OleInitialize(NULL);
    if (!wcscmp(argv[1], L"tell") && argc >= 4) {
        MessageBoxW(NULL, argv[3], argv[2], MB_OK | MB_ICONINFORMATION | MB_SETFOREGROUND | MB_TOPMOST);
        return 0;
    }
    if (!wcscmp(argv[1], L"ask") && argc >= 4)
        return MessageBoxW(NULL, argv[3], argv[2], MB_OKCANCEL | MB_ICONQUESTION | MB_SETFOREGROUND | MB_TOPMOST) == IDOK ? 0 : 1;
    if (wcscmp(argv[1], L"pick") || argc < 4) return 2;
    DeleteFileW(argv[3]);
    if (argc >= 5)
        MessageBoxW(NULL, argv[4], argv[2], MB_OK | MB_ICONINFORMATION | MB_SETFOREGROUND);

    /* The Vista-style dialog in folder mode: an address bar where a path can
     * be typed or pasted, and the places pane (Desktop, Documents, drives). */
    IFileOpenDialog *dlg = NULL;
    if (FAILED(CoCreateInstance(&CLSID_FileOpenDialog, NULL, CLSCTX_INPROC_SERVER, &IID_IFileOpenDialog, (void **)&dlg)))
        return 3;
    FILEOPENDIALOGOPTIONS o = 0;
    IFileOpenDialog_GetOptions(dlg, &o);
    IFileOpenDialog_SetOptions(dlg, o | FOS_PICKFOLDERS | FOS_FORCEFILESYSTEM | FOS_PATHMUSTEXIST);
    IFileOpenDialog_SetTitle(dlg, argv[2]);
    IFileOpenDialog_SetOkButtonLabel(dlg, L"Use this folder");
    /* Start in the phone's storage (D:) when there is one. */
    IShellItem *start = NULL;
    if (GetFileAttributesW(L"D:\\") != INVALID_FILE_ATTRIBUTES &&
        SUCCEEDED(SHCreateItemFromParsingName(L"D:\\", NULL, &IID_IShellItem, (void **)&start))) {
        IFileOpenDialog_SetFolder(dlg, start);
        IShellItem_Release(start);
    }
    int rc = 1;
    if (SUCCEEDED(IFileOpenDialog_Show(dlg, NULL))) {
        IShellItem *item = NULL;
        if (SUCCEEDED(IFileOpenDialog_GetResult(dlg, &item))) {
            wchar_t *path = NULL;
            if (SUCCEEDED(IShellItem_GetDisplayName(item, SIGDN_FILESYSPATH, &path))) {
                rc = out_utf8(path, argv[3]);
                CoTaskMemFree(path);
            }
            IShellItem_Release(item);
        }
    }
    IFileOpenDialog_Release(dlg);
    return rc;
}
