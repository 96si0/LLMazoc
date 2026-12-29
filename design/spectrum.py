"""Adobe Spectrum 2 の公開データから、色とアイコンの Android 用資源を作り直す。

使い方: python -I design/spectrum.py <作業フォルダー> [出力先。省くと app/src/main/res]
作業フォルダーに npm から取得する:
  tok/  @adobe/spectrum-tokens 15.9.1 を展開したもの
  wf/   @adobe/spectrum-css-workflow-icons 5.0.0 を展開したもの
どちらも Apache License 2.0。アイコンを足すときは ICONS に名前を書く。
"""
import json,re,sys,pathlib,xml.etree.ElementTree as E
W=pathlib.Path(sys.argv[1]); R=pathlib.Path(sys.argv[2]) if len(sys.argv)>2 else pathlib.Path(__file__).resolve().parent.parent/'app/src/main/res'
V=json.loads((W/'tok/package/dist/json/variables.json').read_text('utf8'))
def val(v,mode,scale='mobile',d=0):
    if d>12: return '?'
    if isinstance(v,dict):
        if 'sets' in v:
            s=v['sets']
            for k in (mode,scale,'light','desktop'):
                if k in s: return val(s[k],mode,scale,d+1)
        if 'value' in v:
            x=v['value']
            if isinstance(x,str) and re.fullmatch(r'\{[^}]+\}',x): return val(V[x[1:-1]],mode,scale,d+1)
            if isinstance(x,dict): return {k:val({'value':y},mode,scale,d+1) for k,y in x.items()}
            return x
    return v
def hexof(s):
    n=re.findall(r'[\d.]+',s); r,g,b=(int(x) for x in n[:3]); a=round(float(n[3])*255) if len(n)>3 else 255
    return '#%02X%02X%02X%02X'%(a,r,g,b)
C={'base':'background-base-color','layer_1':'background-layer-1-color','layer_2':'background-layer-2-color','elevated':'background-elevated-color',
 **{f'gray_{n}':f'gray-{n}' for n in (25,100,200,300,400,700,800,900)},
 'neutral':'neutral-content-color-default','neutral_down':'neutral-content-color-down','subdued':'neutral-subdued-content-color-default','disabled':'disabled-content-color','disabled_background':'disabled-background-color',
 'accent':'accent-background-color-default','accent_down':'accent-background-color-down','accent_text':'accent-content-color-default',
 'negative':'negative-background-color-default','negative_down':'negative-background-color-down','negative_text':'negative-content-color-default',
 'notice_visual':'notice-visual-color','positive_visual':'positive-visual-color','negative_visual':'negative-visual-color','neutral_visual':'neutral-visual-color','informative_visual':'informative-visual-color',
 'toast':'neutral-subdued-background-color-default','focus':'focus-indicator-color','menu_down':'menu-item-background-color-down','popover_border':'popover-border-color'}
for mode,d in (('light','values'),('dark','values-night')):
    (R/d).mkdir(exist_ok=True)
    x='<?xml version="1.0" encoding="utf-8"?>\n<!-- Adobe Spectrum 2 の design tokens（@adobe/spectrum-tokens 15.9.1、Apache License 2.0）から作った。手で直さない -->\n<resources>\n'
    x+=''.join(f'    <color name="{k}">{hexof(val(V[t],mode))}</color> <!-- {t} -->\n' for k,t in C.items())+'</resources>\n'
    (R/d/'colors.xml').write_text(x,'utf8',newline='\n')
ICONS='MenuHamburger Chat New Edit Bookmark Settings More Copy Refresh ChevronDown ChevronUp ChevronLeft ChevronRight Send Microphone Image File FileText GlobeGrid Search Lightbulb Delete PinOn PinOff Close Checkmark AlertTriangle InfoCircle CheckmarkCircle Key UserAvatar VolumeTwo VisibilityOff Export Import ShareAndroid Download Add CalendarDay Clock Data Prompt Folder FolderMoveTo Properties StickyNote Duplicate Tools RotateCCW Undo OpenIn'.split()
(R/'drawable').mkdir(exist_ok=True)
S='{http://www.w3.org/2000/svg}'
def paths(e):
    for c in e:
        t=c.tag.replace(S,'')
        if t=='g': yield from paths(c)
        elif t=='path': yield c.get('d'),c.get('fill-rule')
        elif t in('circle','ellipse'):
            cx,cy=float(c.get('cx')),float(c.get('cy')); rx=float(c.get('r') or c.get('rx')); ry=float(c.get('r') or c.get('ry'))
            yield f'M{cx-rx},{cy}a{rx},{ry} 0 1,0 {2*rx},0a{rx},{ry} 0 1,0 {-2*rx},0z',None
        elif t=='rect':
            q=lambda k:float(c.get(k) or 0); a,b,w,h,r=q('x'),q('y'),q('width'),q('height'),q('rx')
            if c.get('fill')=='none' or c.get('transform'): raise SystemExit((e,c.attrib))
            yield f'M{a+r},{b}h{w-2*r}a{r},{r} 0 0,1 {r},{r}v{h-2*r}a{r},{r} 0 0,1 {-r},{r}h{-(w-2*r)}a{r},{r} 0 0,1 {-r},{-r}v{-(h-2*r)}a{r},{r} 0 0,1 {r},{-r}z',None
        elif t in('defs','clipPath','title'): pass
        else: raise SystemExit((t,c.attrib))
snake=lambda n:re.sub(r'(?<=[a-z])(?=[A-Z])','_',n).lower()
HEAD='<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="{s}dp" android:height="{s}dp" android:viewportWidth="{v}" android:viewportHeight="{v}">\n'
def vec(ps,fill='#FF000000',ind='    '): return ''.join(f'{ind}<path android:fillColor="{fill}" android:pathData="{d}"{" android:fillType="+chr(34)+"evenOdd"+chr(34) if r=="evenodd" else ""} />\n' for d,r in ps)
NOTE='<!-- Adobe Spectrum 2 のアイコン（@adobe/spectrum-css-workflow-icons 5.0.0、Apache License 2.0）を変換した -->\n'
for n in ICONS:
    ps=list(paths(E.parse(W/f'wf/package/dist/assets/svg/S2_Icon_{n}_20_N.svg').getroot())); assert ps,n
    (R/'drawable'/f'ic_{snake(n)}.xml').write_text(NOTE+HEAD.format(s=20,v=20)+vec(ps)+'</vector>\n','utf8',newline='\n')
(R/'drawable'/'ic_stop.xml').write_text(HEAD.format(s=20,v=20)+vec([('M6.5,5h7a1.5,1.5 0 0,1 1.5,1.5v7a1.5,1.5 0 0,1 -1.5,1.5h-7a1.5,1.5 0 0,1 -1.5,-1.5v-7a1.5,1.5 0 0,1 1.5,-1.5z',None)])+'</vector>\n','utf8',newline='\n')
chat=list(paths(E.parse(W/'wf/package/dist/assets/svg/S2_Icon_Chat_20_N.svg').getroot()))
(R/'drawable'/'launcher_mark.xml').write_text(NOTE+HEAD.format(s=108,v=108)+'    <group android:translateX="30" android:translateY="30" android:scaleX="2.4" android:scaleY="2.4">\n'+vec(chat,'#FFFFFFFF','        ')+'    </group>\n</vector>\n','utf8',newline='\n')
(R/'mipmap-anydpi').mkdir(exist_ok=True)
(R/'mipmap-anydpi'/'ic_launcher.xml').write_text('<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n    <background android:drawable="@color/launcher" />\n    <foreground android:drawable="@drawable/launcher_mark" />\n    <monochrome android:drawable="@drawable/launcher_mark" />\n</adaptive-icon>\n','utf8',newline='\n')
print(len(ICONS),'icons',len(C),'colors')
