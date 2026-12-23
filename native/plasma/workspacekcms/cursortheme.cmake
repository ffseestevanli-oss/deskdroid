# DeskDroid: plasma-workspace's kcms/cursortheme/CMakeLists.txt without
# plasma-apply-cursortheme (a program; the page applies themes itself, and
# KWin reads the theme from kcminputrc). Plasma 6.8 reads Xcursor themes with
# its own xcursor.c, so there's no X11 here.
add_definitions(-DTRANSLATION_DOMAIN=\"kcm_cursortheme\")
kcmutils_add_qml_kcm(kcm_cursortheme)
target_sources(kcm_cursortheme PRIVATE
    xcursor/thememodel.cpp
    xcursor/cursortheme.cpp
    xcursor/xcursortheme.cpp
    xcursor/previewwidget.cpp
    xcursor/sortproxymodel.cpp
    ../kcms-common.cpp
    kcmcursortheme.cpp
    xcursor/xcursor.c
)
include_directories(${CMAKE_CURRENT_SOURCE_DIR}/xcursor/)
kcmutils_generate_module_data(kcm_cursortheme
    MODULE_DATA_HEADER cursorthemedata.h
    MODULE_DATA_CLASS_NAME CursorThemeData
    SETTINGS_HEADERS cursorthemesettings.h launchfeedbacksettings.h
    SETTINGS_CLASSES CursorThemeSettings LaunchFeedbackSettings
)
kconfig_add_kcfg_files(kcm_cursortheme cursorthemesettings.kcfgc GENERATE_MOC)
kconfig_add_kcfg_files(kcm_cursortheme launchfeedbacksettings.kcfgc GENERATE_MOC)
target_link_libraries(kcm_cursortheme PRIVATE
    Qt::DBus Qt::Quick
    KF6::Archive KF6::KCMUtils KF6::DBusAddons KF6::I18n KF6::GuiAddons KF6::WindowSystem
    KF6::KIOCore KF6::KIOWidgets KF6::NewStuffCore KF6::KCMUtilsQuick
)
# Its save() starts plasma-setup-xwayland, which isn't here (no XWayland).
target_compile_definitions(kcm_cursortheme PRIVATE CMAKE_INSTALL_FULL_LIBEXECDIR="${CMAKE_INSTALL_FULL_LIBEXECDIR}")
install(FILES cursorthemesettings.kcfg DESTINATION ${KDE_INSTALL_KCFGDIR})
install(FILES launchfeedbacksettings.kcfg DESTINATION ${KDE_INSTALL_KCFGDIR})
install(FILES xcursor/xcursor.knsrc DESTINATION ${KDE_INSTALL_KNSRCDIR})
