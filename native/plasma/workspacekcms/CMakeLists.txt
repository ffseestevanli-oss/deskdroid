# DeskDroid: plasma-workspace's settings pages for System Settings ›
# Appearance & Style: Colors, Icons, Plasma Style, Application Style,
# Fonts, Cursors, Wallpaper, System Sounds and Global Theme; and System ›
# Autostart.
# WORKSPACE_SRC is plasma-workspace's source. There's no X11 here: the pages' X11 code is
# behind HAVE_X11, and X11::X11 is an empty target for the few that link it
# unconditionally.
cmake_minimum_required(VERSION 3.16)
project(plasma-workspace)
set(PROJECT_VERSION "6.8.3")
set(PROJECT_VERSION_MAJOR 6)
set(PROJECT_VERSION_MINOR 8)
set(PROJECT_VERSION_PATCH 3)

set(QT_MIN_VERSION "6.11.0")
set(KF6_MIN_VERSION "6.30.0")
set(CMAKE_CXX_STANDARD 23) # as plasma-workspace 6.8
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(ECM ${KF6_MIN_VERSION} REQUIRED NO_MODULE)
set(CMAKE_MODULE_PATH ${ECM_MODULE_PATH} ${WORKSPACE_SRC}/cmake)

include(KDEInstallDirs)
include(KDECMakeSettings)
include(KDECompilerSettings NO_POLICY_SCOPE)
include(GenerateExportHeader)
include(CMakePackageConfigHelpers)
include(ECMQtDeclareLoggingCategory)

# The empty X11 target comes first: once the prefix has a libX11 (KWin's X11
# support), a KF6 dependency's FindX11 would make a real one, which these
# KCMs must not link, and a second add_library of it is an error.
add_library(X11::X11 INTERFACE IMPORTED)
find_package(Qt6 ${QT_MIN_VERSION} CONFIG REQUIRED COMPONENTS Core DBus Gui Qml Quick Svg Widgets Xml)
find_package(KF6 ${KF6_MIN_VERSION} REQUIRED COMPONENTS
    Archive ColorScheme Config CoreAddons DBusAddons GuiAddons I18n IconThemes JobWidgets
    KCMUtils KIO NewStuff Package Service Svg WindowSystem XmlGui)
find_package(KF6Config ${KF6_MIN_VERSION} REQUIRED COMPONENTS Qml)
find_package(Plasma 6.8.3 REQUIRED)
find_package(PlasmaQuick 6.8.3 REQUIRED)
find_package(PlasmaActivities 6.8.3 REQUIRED)
find_package(Breeze 6.8.3 CONFIG)
find_package(Union 6.8.3 CONFIG REQUIRED) # Application Style lists its styles (build_union)
find_package(Fontconfig REQUIRED)
find_package(Canberra REQUIRED) # build_libcanberra
find_package(LibKWorkspace 6.8.3 CONFIG REQUIRED) # plasmashell's (build_plasmashell)

set(HAVE_X11 0)
set(HAVE_FONTCONFIG 1)
set(PLASMA_RELATIVE_DATA_INSTALL_DIR "plasma")
configure_file(${WORKSPACE_SRC}/config-X11.h.cmake ${CMAKE_CURRENT_BINARY_DIR}/config-X11.h)
configure_file(${WORKSPACE_SRC}/config-workspace.h.cmake ${CMAKE_CURRENT_BINARY_DIR}/config-workspace.h)
include_directories(${CMAKE_CURRENT_BINARY_DIR})

add_definitions(-DQT_NO_URL_CAST_FROM_STRING)
remove_definitions(-DQT_NO_CAST_FROM_ASCII -DQT_NO_CAST_TO_ASCII -DQT_NO_CAST_FROM_BYTEARRAY)

set(KDED_DBUS_INTERFACE ${CMAKE_CURRENT_SOURCE_DIR}/org.kde.kded6.xml) # no kded here

add_subdirectory(${WORKSPACE_SRC}/startkde/plasmaautostart plasmaautostart)
# Plasma 6.6: global themes are applied by libklookandfeel (Global Theme,
# and plasma-apply-lookandfeel).
add_subdirectory(${WORKSPACE_SRC}/libklookandfeel libklookandfeel)
add_subdirectory(${WORKSPACE_SRC}/kcms/colors colors)
add_subdirectory(${WORKSPACE_SRC}/kcms/icons icons)
add_subdirectory(${WORKSPACE_SRC}/kcms/desktoptheme desktoptheme)
add_subdirectory(${WORKSPACE_SRC}/kcms/style style)
add_subdirectory(${WORKSPACE_SRC}/kcms/lookandfeel lookandfeel)

# Fonts: fonts.cmake in place of kcms/fonts/CMakeLists.txt (build_kcms_workspace).
add_subdirectory(${WORKSPACE_SRC}/kcms/fonts fonts)
# Cursors: cursortheme.cmake in place of its CMakeLists.txt.
add_subdirectory(${WORKSPACE_SRC}/kcms/cursortheme cursortheme)
# Wallpaper: the desktop's wallpaper, set in plasmashell over D-Bus.
# Its DefaultWallpaper is a static library in wallpapers/ (Plasma 6.8), built
# here on its own.
add_library(plasma_defaultwallpaper STATIC ${WORKSPACE_SRC}/wallpapers/defaultwallpaper.cpp)
set_property(TARGET plasma_defaultwallpaper PROPERTY POSITION_INDEPENDENT_CODE ON)
target_include_directories(plasma_defaultwallpaper PUBLIC ${WORKSPACE_SRC}/wallpapers)
target_link_libraries(plasma_defaultwallpaper PUBLIC KF6::Package PRIVATE KF6::ConfigCore Plasma::Plasma)
add_subdirectory(${WORKSPACE_SRC}/kcms/wallpaper wallpaper)
# System Sounds: the sound theme for notifications (libcanberra, as KNotifications).
add_subdirectory(${WORKSPACE_SRC}/kcms/soundtheme soundtheme)
# System › Autostart: apps and login, logout and pre-startup scripts. No
# systemd here (HAVE_SYSTEMD 0): the page shows no unit state. plasmashell
# starts the entries (plasmashell/autostart-deskdroid.cpp), the app the
# pre-startup and logout scripts (Autostart.kt).
add_subdirectory(${WORKSPACE_SRC}/kcms/autostart autostart)
