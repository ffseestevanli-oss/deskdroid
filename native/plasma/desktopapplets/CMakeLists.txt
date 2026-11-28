# DeskDroid: plasma-desktop's panel containment and its two application
# menus, Kickoff and Application Menu (Kicker). Since Plasma 6.6 they are
# compiled applets (their QML inside the plugin) instead of packages, so
# they're built from plasma-desktop's source (DESKTOP_SRC), patched by
# patches/desktoppackage/menus.py first.
cmake_minimum_required(VERSION 3.16)
project(deskdroid-desktopapplets)

set(QT_MIN_VERSION "6.10.0")
set(KF6_MIN_VERSION "6.22.0")
set(PROJECT_DEP_VERSION "6.6.0")
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(ECM ${KF6_MIN_VERSION} REQUIRED NO_MODULE)
set(CMAKE_MODULE_PATH ${ECM_MODULE_PATH})

include(KDEInstallDirs)
include(KDECMakeSettings)
include(KDECompilerSettings NO_POLICY_SCOPE)
include(ECMQmlModule)

find_package(Qt6 ${QT_MIN_VERSION} CONFIG REQUIRED COMPONENTS Core Gui Qml Quick)
# What Plasma::Plasma links to (its config leaves finding them to us).
find_package(KF6 ${KF6_MIN_VERSION} REQUIRED COMPONENTS Config CoreAddons I18n Package Svg WindowSystem GuiAddons)
find_package(Plasma ${PROJECT_DEP_VERSION} REQUIRED)

add_subdirectory(${DESKTOP_SRC}/containments/panel panel)
add_subdirectory(${DESKTOP_SRC}/applets/kickoff kickoff)
add_subdirectory(${DESKTOP_SRC}/applets/kicker kicker)
