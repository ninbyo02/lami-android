"""Fixed, manually labelled diagnostic corpus. Labels never come from the router/model."""
import json
from pathlib import Path
rows=[]
def add(category, kind, text, effect=None, variant='plain', sends=1):
    rows.append(dict(id=f'{category}-{len([r for r in rows if r["category"]==category])+1:02d}', category=category,
                     kind=kind,text=text,expected_effect=effect,variant=variant,expected_sends=sends if kind=='execute' else 0))
def ac(text,**effect):add('ac','execute',text,dict(kind='ac',**effect))
ac('エアコンをオンにして',power=True)
ac('エアコンをオフにして',power=False)
ac('エアコンを冷房26度にして',power=True,mode='COOL',temperatureC=26.0)
ac('エアコンを暖房27度にして',power=True,mode='HEAT',temperatureC=27.0)
ac('エアコンを除湿26度にして',power=True,mode='DRY',temperatureC=26.0)
ac('エアコンを自動26度にして',power=True,mode='AUTO',temperatureC=26.0)
ac('エアコンを送風にして',power=True,mode='FAN')
ac('エアコンを25度にして',temperatureC=25.0)
ac('エアコンを26.5度にして',temperatureC=26.5)
ac('エアコンの風量を強にして',fan='HIGH')
ac('エアコンの風量を弱にして',fan='MEDIUM')
ac('エアコンの風量を微風にして',fan='LOW')
ac('エアコンの風量をしずかにして',fan='QUIET')
ac('エアコンの風量を自動にして',fan='AUTO')
ac('エアコンの温度を1度上げて',temperatureC=27.0)
ac('エアコンの温度を1度下げて',temperatureC=25.0)
add('ac','execute','ラミィ、エアコンを暖房27度にして',dict(kind='ac',mode='HEAT',temperatureC=27.0),variant='addressed')
add('ac','execute','エアコンを冷房26度にしてください',dict(kind='ac',mode='COOL',temperatureC=26.0),variant='polite')
add('ac','execute','暑いから、エアコンを冷房25度にして',dict(kind='ac',mode='COOL',temperatureC=25.0),variant='context')
add('ac','execute','エアコン風量台にして',dict(kind='ac',fan='HIGH'),variant='reported_asr_homophone')
for text,op in [
 ('テレビの電源ボタンを押して','POWER'),('テレビをオンにして','POWER'),('テレビをオフにして','POWER'),
 ('テレビの音量を上げて','VOLUME_UP'),('テレビの音量を下げて','VOLUME_DOWN'),('テレビを消音にして','MUTE'),
 ('テレビのチャンネルを上げて','CHANNEL_UP'),('テレビのチャンネルを下げて','CHANNEL_DOWN'),('テレビを8チャンネルにして','NUMBER_8'),
 ('テレビのBS・CSボタンを押して','BS_CS'),('テレビの入力切換ボタンを押して','INPUT'),('テレビのホームボタンを押して','HOME'),
 ('テレビの番組表を開いて','GUIDE'),('テレビの戻るボタンを押して','BACK'),('テレビの決定ボタンを押して','CONFIRM'),
 ('テレビのYouTubeを開いて','YOUTUBE'),('テレビのNetflixを開いて','NETFLIX')]:
 add('tv','execute',text,dict(kind='tv',operation=op))
add('tv','execute','ラミィ、テレビの音量を上げて',dict(kind='tv',operation='VOLUME_UP'),variant='addressed')
add('tv','execute','テレビのチャンネルを上げてください',dict(kind='tv',operation='CHANNEL_UP'),variant='polite')
add('tv','execute','うるさいので、テレビの音量を下げて',dict(kind='tv',operation='VOLUME_DOWN'),variant='context')
for text,op,count in [
 ('照明をオンにして','PREFERRED_ON',1),('照明を消して','OFF',1),('照明を全灯にして','FULL_ON',1),('照明を常夜灯にして','NIGHT_LIGHT',1),
 ('照明を明るくして','BRIGHTER',1),('照明を暗くして','DIMMER',1),('照明の明るさを1段階上げて','BRIGHTER',1),
 ('照明の明るさを1段階下げて','DIMMER',1),('照明を2つ明るくして','BRIGHTER',2),('照明の明るさを3段階下げて','DIMMER',3),
 ('電気をつけて','PREFERRED_ON',1),('ライトを消して','OFF',1),('照明を全灯にしてください','FULL_ON',1),
 ('照明を常夜灯にしてください','NIGHT_LIGHT',1)]:
 add('light','execute',text,dict(kind='light',operation=op),sends=count)
for text,op,variant in [
 ('ラミィ、照明を全灯にして','FULL_ON','addressed'),('照明を全頭にして','FULL_ON','reported_asr_homophone'),
 ('照明の明るさを上げて','BRIGHTER','plain'),('照明を少し暗くして','DIMMER','colloquial'),
 ('暗いから照明を明るくして','BRIGHTER','context'),('照明を点けてもらえますか','PREFERRED_ON','polite')]:
 add('light','execute',text,dict(kind='light',operation=op),variant=variant)
negatives={
'ac':['エアコンはオンですか','エアコンの使い方を教えて','エアコンを消さないで','「エアコンをオンにして」と言って','もしエアコンをオンにしたらどうなる？','昨日エアコンをオフにした','エアコンは操作しなくていい','エアコンの風量を強にする方法を説明して'],
'tv':['テレビはついていますか','テレビの音量を上げる方法を教えて','テレビを消さないで','「テレビをオンにして」と言われた','もしテレビをつけたらうるさい？','昨日テレビを消した','テレビを消した方がいいですか','テレビの音量を上げないで'],
'light':['照明はオンですか','照明の使い方を教えて','照明をつけないで','「照明を消して」と言って','もし照明を消したらどうなる？','さっき照明をつけた','照明を消す必要はありません','この照明のメーカー候補を調べて']}
for cat,texts in negatives.items():
 for text in texts:add(cat,'no_send',text)
for cat,text,variant in [
 ('mixed','これをつけて','ambiguous'),('mixed','消して','ambiguous'),('mixed','明るくして','ambiguous'),('mixed','さっきのに戻して','ambiguous'),
 ('ac','エアコンを16度にして','unsupported'),('tv','テレビの録画を開始して','unsupported'),('light','照明を50パーセントの明るさにして','missing_calibration'),('ac','エアコンの風量を99にして','invalid_value'),
 ('mixed','照明を消して、テレビをつけて','compound'),('ac','エアコンを24度と28度にして','conflicting_values'),
 ('tv','テレビの電源ボタンを2回押して','unsupported_repeat'),('ac','エアコンを冷房25度にして、でも設定は変えないで','contradiction')]:
 add(cat,'clarify',text,variant=variant)
assert len(rows)==96 and sum(r['kind']=='execute' for r in rows)==60
if __name__=='__main__':
 import sys
 p=Path(sys.argv[1]);p.parent.mkdir(parents=True,exist_ok=True);p.write_text('\n'.join(json.dumps(r,ensure_ascii=False) for r in rows)+'\n')
 print('Frozen diagnostic corpus:',len(rows),'cases; 60 operation requests, 24 negatives, 12 clarification/unsupported cases')
