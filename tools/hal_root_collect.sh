#!/system/bin/sh
# CLKCamera 0.6x 排查：root 侧只读采集（satparam / 相机数据 / camera3rd 二进制）
OUT=/data/local/tmp/halroot
rm -rf "$OUT"
mkdir -p "$OUT/data_vendor_camera" "$OUT/vendor_bin" "$OUT/vendor_lib" "$OUT/vendor_etc_camera"
chmod 777 "$OUT"

echo "=== id ==="
id

echo "=== satparam.txt ==="
ls -laZ /data/vendor/camera/satparam.txt 2>&1
cat /data/vendor/camera/satparam.txt 2>&1
echo

echo "=== /data/vendor/camera sizes ==="
du -sh /data/vendor/camera/* 2>/dev/null

echo "=== metadata dir ==="
ls -laZ /data/vendor/camera/metadata 2>&1

# 小体积关键数据文件
for f in \
  /data/vendor/camera/satparam.txt \
  /data/vendor/camera/camera_config_dump.bin \
  /data/vendor/camera/vivo_gpu_config.dat \
  /data/vendor/camera/VivoRawZoomGpuBinaries.bin ; do
  [ -f "$f" ] && cp -a "$f" "$OUT/data_vendor_camera/" 2>&1
done
cp -a /data/vendor/camera/metadata "$OUT/data_vendor_camera/" 2>&1

# coredump 只列目录（可能很大）
ls -laZ /data/vendor/camera/coredump > "$OUT/coredump_listing.txt" 2>&1

# persist 相机分区
ls -laZ /persist/camera > "$OUT/persist_camera.txt" 2>&1

# camera3rd / vivo camera HAL 二进制（供主机侧 strings 分析）
for f in \
  /vendor/bin/hw/vendor.vivo.hardware.camera3rd.provider@1.0-service \
  /vendor/lib64/hw/vendor.vivo.hardware.camera3rd.provider@1.0-impl.so \
  /vendor/lib64/hw/vendor.vivo.hardware.camera.provider@1.0-impl.so \
  /vendor/lib64/hw/vendor.vivo.hardware.camera.vivodevice@1.0-impl.so \
  /vendor/lib64/hw/com.qti.chi.override.so \
  /vendor/lib64/hw/camera.qcom.so \
  /vendor/lib64/libvivosat.so ; do
  if [ -e "$f" ]; then
    if [ "${f##*/}" = "com.qti.chi.override.so" ] || [ "${f##*/}" = "camera.qcom.so" ] || [ "${f##*/}" = "libvivosat.so" ]; then
      cp -a "$f" "$OUT/vendor_lib/" 2>&1
    else
      cp -a "$f" "$OUT/vendor_bin/" 2>&1
    fi
  else
    echo "MISSING $f"
  fi
done

# vivo/PD2256 相机配置（普通 shell 通常也可读，root 下统一留档）
cp -a /vendor/etc/camera/. "$OUT/vendor_etc_camera/" 2>&1

cp /vendor/etc/init/vendor.vivo.hardware.camera3rd.provider@1.0-service.rc "$OUT/" 2>&1

# KSU 模块清单（上下文，不读模块私有数据）
ls -la /data/adb/modules > "$OUT/ksu_modules.txt" 2>&1

chmod -R 777 "$OUT" 2>/dev/null
echo "=== DONE ==="
find "$OUT" -type f | while read -r f; do ls -la "$f"; done
