# DeskDroid: System Settings › Display & Monitor › Display Settings, in place
# of KDE's Display Configuration (kscreen, which needs a Linux PC's outputs).
# Scaling for the phone's screen and a monitor, the graphics backend Linux
# apps use, and the Legacy Graphics Compatibility Fall back. Scales go to the app at once as
# open requests (deskdroid:scale:..., app/.../DisplaySettings.kt), set with
# the DD menu's own code; [Graphics] is saved in deskdroidrc in XDG_CONFIG_HOME
# (the app's files/config) for the GPU code.
cmake_minimum_required(VERSION 3.16)
project(deskdroid-displaysettings)

set(QT_MIN_VERSION "6.8.0")
set(KF6_MIN_VERSION "6.14.0")
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(ECM ${KF6_MIN_VERSION} REQUIRED NO_MODULE)
set(CMAKE_MODULE_PATH ${ECM_MODULE_PATH})

include(KDEInstallDirs)
include(KDECMakeSettings)
include(KDECompilerSettings NO_POLICY_SCOPE)

find_package(Qt6 ${QT_MIN_VERSION} CONFIG REQUIRED COMPONENTS Core Gui Qml Quick)
find_package(KF6 ${KF6_MIN_VERSION} REQUIRED COMPONENTS Config CoreAddons I18n KCMUtils)

kcmutils_add_qml_kcm(kcm_displaysettings SOURCES displaysettings.cpp INSTALL_NAMESPACE "plasma/kcms/systemsettings")
target_link_libraries(kcm_displaysettings PRIVATE Qt::Core Qt::Gui Qt::Quick KF6::ConfigCore KF6::CoreAddons KF6::I18n KF6::KCMUtilsQuick)
