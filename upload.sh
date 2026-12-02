#!/data/data/com.termux/files/usr/bin/bash
# Jalankan di dalam folder project: bash upload.sh
set -e
pkg install -y git curl >/dev/null 2>&1 || true

read -p "Username GitHub: " U
read -p "Email GitHub: " E
read -p "Nama repo baru: " R
read -s -p "Token GitHub (scope: repo): " T; echo

git config --global user.name "$U"
git config --global user.email "$E"

echo "Membuat repo..."
curl -s -X POST -H "Authorization: token $T" \
  -d "{\"name\":\"$R\",\"private\":false}" \
  https://api.github.com/user/repos | grep -E '"html_url"|"message"' | head -2

rm -rf .git
git init -q -b main
git add .
git commit -qm "Auto Switcher"
git remote add origin "https://$U:$T@github.com/$U/$R.git"
git push -u origin main
git remote set-url origin "https://github.com/$U/$R.git"

echo ""
echo "Selesai. Tunggu build 3-5 menit di:"
echo "https://github.com/$U/$R/actions"
echo "Lalu buka run terbaru > Artifacts > AutoSwitcher-debug-apk"
