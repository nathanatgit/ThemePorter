#!/bin/bash
# usage: luma.sh video  -> prints per-region stats and frame jumps
cd "$(dirname "$1")"; V=$(basename "$1"); D=.; B=$(basename "$V" .mp4)
declare -A R=( [card]="1000:300:100:1520" [cardctl]="900:120:150:1730" [deck]="900:30:150:1872" [clock]="900:600:150:450" [widgets]="1100:150:60:2270" [top]="1100:200:60:40" )
for k in "${!R[@]}"; do
  ffmpeg -v error -i "$V" -vf "crop=${R[$k]},signalstats,metadata=print:key=lavfi.signalstats.YAVG:file=$D/$B.$k.txt" -f null - 
  grep -o 'YAVG=[0-9.]*' "$D/$B.$k.txt" | cut -d= -f2 > "$D/$B.$k.y"
  awk -v k=$k 'NR>1{d=$1-p; if(d<0)d=-d; if(d>0.8){j++; if(j<=12) js=js" "NR":"sprintf("%.1f",$1-p)}} {p=$1; if(NR==1||$1<mn)mn=$1; if(NR==1||$1>mx)mx=$1} END{printf "%-8s n=%d min=%.2f max=%.2f range=%.2f jumps>0.8=%d%s\n",k,NR,mn,mx,mx-mn,j,js}' "$D/$B.$k.y"
done
