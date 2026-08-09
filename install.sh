#!/data/data/com.termux/files/usr/bin/bash


echo "安装B站下载器"


pkg update -y

pkg install python ffmpeg -y

pip install -U yt-dlp


chmod +x bilibili.sh


echo ""
echo "安装完成"
echo "使用:"
echo "./bilibili.sh 视频链接"
