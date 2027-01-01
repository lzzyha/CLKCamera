#!/system/bin/sh
# 修复 vivo X Flip 外屏 SystemUI 崩溃循环：
# SystemUIPlugin 的私有库符号链接被标成 system_data_root_file，
# 导致 libLockProcess.so 依赖 libvivolog.so 时 linker 命名空间拒绝加载，
# KeyguardWallpaperManager 每约 4 秒拖崩 com.android.systemui，外屏表现为闪烁/反复刷新。
#
# 必须以 root 运行：
#   adb push fix_systemui_symlink_context.sh /data/local/tmp/
#   adb shell su -c "sh /data/local/tmp/fix_systemui_symlink_context.sh --restart"

LIB=/system/priv-app/SystemUIPlugin/lib/arm64
CONTEXT=u:object_r:system_file:s0
RESTART=0

[ "$1" = "--restart" ] && RESTART=1

for name in libffavc.so libmmkv.so libpag.so libvivolog.so; do
    path="$LIB/$name"
    if [ -L "$path" ]; then
        echo "relabel symlink: $path"
        chcon -h "$CONTEXT" "$path"
    elif [ -e "$path" ]; then
        echo "skip non-symlink: $path"
    else
        echo "missing: $path"
    fi
done

ls -lZ "$LIB"/libffavc.so "$LIB"/libmmkv.so "$LIB"/libpag.so "$LIB"/libvivolog.so 2>/dev/null

if [ "$RESTART" = "1" ]; then
    echo "restarting com.android.systemui..."
    killall com.android.systemui 2>/dev/null || true
fi
