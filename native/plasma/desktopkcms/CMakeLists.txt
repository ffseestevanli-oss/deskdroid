# DeskDroid: plasma-desktop's settings pages for System Settings: Workspace ›
# General Behavior (kcm_workspace), the Quick Settings start page
# (kcm_landingpage), Colors & Themes › Splash Screen (kcm_splashscreen),
# Keyboard › Shortcuts (kcm_keys) and Accessibility (kcm_access).
# DESKTOP_SRC is plasma-desktop's source.
cmake_minimum_required(VERSION 3.16)
project(plasma-desktop)
set(PROJECT_VERSION "6.8.3")
set(PROJECT_VERSION_MAJOR 6)

set(QT_MIN_VERSION "6.10.0")
set(KF6_MIN_VERSION "6.22.0")
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(ECM ${KF6_MIN_VERSION} REQUIRED NO_MODULE)
set(CMAKE_MODULE_PATH ${ECM_MODULE_PATH})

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
find_package(Qt6 ${QT_MIN_VERSION} CONFIG REQUIRED COMPONENTS Core DBus Gui Qml Quick Widgets)
find_package(KF6 ${KF6_MIN_VERSION} REQUIRED COMPONENTS Config CoreAddons GlobalAccel GuiAddons I18n KCMUtils KIO
    NewStuff NotifyConfig Package Service WindowSystem XmlGui)
find_package(Plasma 6.8.3 REQUIRED)
find_package(PlasmaQuick 6.8.3 REQUIRED)
find_package(LibKWorkspace 6.8.3 CONFIG REQUIRED) # plasmashell's (build_plasmashell)
find_package(PlasmaActivitiesStats 6.8.3 CONFIG REQUIRED)
find_package(LibKLookAndFeel 6.8.3 CONFIG REQUIRED) # Quick Settings' theme switching (build_kcms_workspace)

# KF 6.32's KCMUtilsQuick no longer hands its users Qt Qml's headers.
link_libraries(Qt6::Qml)
remove_definitions(-DQT_NO_CAST_FROM_ASCII -DQT_STRICT_ITERATORS -DQT_NO_CAST_FROM_BYTEARRAY -DQT_NO_KEYWORDS)
add_subdirectory(${DESKTOP_SRC}/kcms/workspaceoptions workspaceoptions)
add_subdirectory(${DESKTOP_SRC}/kcms/landingpage landingpage)
add_subdirectory(${DESKTOP_SRC}/kcms/ksplash ksplash)
add_subdirectory(${DESKTOP_SRC}/kcms/keys keys)
# Accessibility: KWin's Sticky, Bounce and Mouse Keys plugins, its shake-cursor
# and colour-blindness effects read what it saves. It links X11 for nothing
# it does on Wayland: an empty target here.
add_subdirectory(${DESKTOP_SRC}/kcms/access access)
