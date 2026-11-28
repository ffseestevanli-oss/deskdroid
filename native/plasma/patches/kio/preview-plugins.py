#!/usr/bin/env python3
"""Thumbnails for every caller of KIO's PreviewJob.

The wallpaper picker asks for KIO::PreviewJob::availablePlugins() from QML's
image threads, several at once, and the list of thumbnailers is a static
filled on first use with no lock: threads that came in while it was being
filled got an empty or partial list, so nothing was enabled and no image got
a thumbnail. The list is filled under a lock now, and a job given an empty
list of plugins uses the user's (or KDE's default) ones instead of none.
(KF 6.32: the list lives in FilePreviewJob, and the worker's image header is
read upstream even without shared memory, so that fix is gone.)"""
import sys
src = sys.argv[1] + "/src/gui/"

p = src + "filepreviewjob.cpp"
t = open(p).read()
old = """    static QList<KPluginMetaData> jsonMetaDataPlugins;
    if (jsonMetaDataPlugins.isEmpty()) {"""
new = """    static QList<KPluginMetaData> jsonMetaDataPlugins;
    static QMutex jsonMetaDataPluginsLock;
    QMutexLocker jsonMetaDataPluginsLocker(&jsonMetaDataPluginsLock);
    if (jsonMetaDataPlugins.isEmpty()) {"""
assert t.count(old) == 1, "loadAvailablePlugins"
t = t.replace(old, new)
t = t.replace("#include <QMimeDatabase>", "#include <QMimeDatabase>\n#include <QMutex>", 1)
assert "#include <QMutex>" in t
open(p, "w").write(t)

p = src + "previewjob.cpp"
t = open(p).read()
old = """    if (enabledPlugins) {
        d->setupData.enabledPluginIds = *enabledPlugins;"""
new = """    if (enabledPlugins && !enabledPlugins->isEmpty()) {
        d->setupData.enabledPluginIds = *enabledPlugins;"""
assert t.count(old) == 1, "constructor"
t = t.replace(old, new)
open(p, "w").write(t)

# Thumbnails are saved in <cache>/thumbnails/<size>/, made with a plain
# mkdir of the size folder: on Linux thumbnails/ is always there already, here
# it wasn't, so nothing could be cached and its device check failed.
p = src + "thumbnailcache_p.cpp"
t = open(p).read()
old = """    return QDir::cleanPath(QStandardPaths::writableLocation(QStandardPaths::GenericCacheLocation) + QLatin1String("/thumbnails")) + QLatin1Char('/');"""
assert t.count(old) == 1, "rootPath"
t = t.replace(old, """    const QString root = QDir::cleanPath(QStandardPaths::writableLocation(QStandardPaths::GenericCacheLocation) + QLatin1String("/thumbnails")) + QLatin1Char('/');
    QDir().mkpath(root);
    return root;""")
open(p, "w").write(t)
