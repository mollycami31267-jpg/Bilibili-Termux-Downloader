#!/data/data/com.termux/files/usr/bin/bash


echo "======================"
echo " Bilibili Downloader "
echo "======================"


URL=$1


if [ -z "$URL" ]; then
    echo "请输入B站视频链接"
    echo "示例:"
    echo "bilibili https://www.bilibili.com/video/BVxxxx"
    exit 1
fi


SAVE="/storage/emulated/0/Download"


echo "开始下载..."
echo "保存位置:"
echo "$SAVE"


yt-dlp \
--force-ipv4 \
--merge-output-format mp4 \
-f "bv*+ba/b" \
-o "$SAVE/%(title)s.%(ext)s" \
"$URL"


echo ""
echo "下载完成!"
