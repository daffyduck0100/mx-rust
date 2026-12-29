from PIL import Image, ImageDraw, ImageFont
import os
S=1024
BLUE=(33,150,243,255)
ORANGE=(255,122,0,255)
WHITE=(255,255,255,255)
img=Image.new('RGBA',(S,S),BLUE)  # full-bleed solid blue, no white/transparent corners
d=ImageDraw.Draw(img)
# Bigger play triangle, centered slightly left to balance R badge
d.polygon([(0.36*S,0.27*S),(0.36*S,0.73*S),(0.74*S,0.50*S)], fill=WHITE)
# Bigger R badge top-right, no white ring behind it
cx,cy,r=0.77*S,0.22*S,0.165*S
d.ellipse([cx-r,cy-r,cx+r,cy+r], fill=ORANGE)
# R letter
font_path='/usr/share/fonts/truetype/dejavu/DejaVuSans-Bold.ttf'
font=ImageFont.truetype(font_path, int(0.225*S))
bbox=d.textbbox((0,0),'R',font=font)
tw,th=bbox[2]-bbox[0],bbox[3]-bbox[1]
d.text((cx-tw/2-bbox[0], cy-th/2-bbox[1]),'R',font=font,fill=WHITE)
img.save('/tmp/mx-rust-icon-preview.png')
sizes={'mipmap-mdpi':48,'mipmap-hdpi':72,'mipmap-xhdpi':96,'mipmap-xxhdpi':144,'mipmap-xxxhdpi':192}
base='/home/hatch/workspace/mx-rust/app/src/main/res'
for folder,size in sizes.items():
    out=img.resize((size,size), Image.LANCZOS)
    out.save(os.path.join(base,folder,'ic_launcher.png'))
    out.save(os.path.join(base,folder,'ic_launcher_round.png'))
print('done')
