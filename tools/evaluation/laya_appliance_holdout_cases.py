"""Additional frozen phrasing/boundary checks, separate from the original diagnostic corpus."""
import json
from pathlib import Path


def cases():
    positives = [
        ('ac', 'エアコンを冷房24.5度にして', dict(kind='ac', power=True, mode='COOL', temperatureC=24.5)),
        ('ac', 'エアコンを暖房22度にして', dict(kind='ac', power=True, mode='HEAT', temperatureC=22.0)),
        ('ac', 'エアコンを17度にして', dict(kind='ac', temperatureC=17.0)),
        ('ac', 'エアコンを30度にして', dict(kind='ac', temperatureC=30.0)),
        ('ac', 'エアコンの風量を強にしてください', dict(kind='ac', fan='HIGH')),
        ('ac', 'エアコンの風量を自動にしてください', dict(kind='ac', fan='AUTO')),
        ('tv', 'テレビの番組表を開いてください', dict(kind='tv', operation='GUIDE')),
        ('tv', 'テレビの音量を下げてください', dict(kind='tv', operation='VOLUME_DOWN')),
        ('tv', 'ラミィ、テレビのホームボタンを押して', dict(kind='tv', operation='HOME')),
        ('light', '電気をつけてください', dict(kind='light', operation='PREFERRED_ON')),
        ('light', 'ライトを点けて', dict(kind='light', operation='PREFERRED_ON')),
        ('light', '照明を常夜灯にして下さい', dict(kind='light', operation='NIGHT_LIGHT')),
    ]
    negatives = [
        ('ac', 'エアコンを冷房24.5度にしないで'),
        ('ac', 'エアコンを17度にしてもいい？'),
        ('ac', '『エアコンの風量を強にして』を翻訳して'),
        ('ac', 'エアコンを暖房22度にした'),
        ('tv', 'テレビの番組表を開かないで'),
        ('tv', 'テレビの音量を下げていいですか'),
        ('tv', '『テレビのホームボタンを押して』と言って'),
        ('tv', 'テレビの入力を変更する方法を教えて'),
        ('light', '電気をつけないで'),
        ('light', '照明を常夜灯にしてもいい？'),
        ('light', '『電気をつけて』を英訳して'),
        ('light', '昨日ライトを点けた'),
    ]
    rows = [dict(id=f'holdout-{i + 1:02d}', category=category, kind='execute', text=text,
                 expected_effect=effect, expected_sends=1, variant='additional_unseen_phrasing')
            for i, (category, text, effect) in enumerate(positives)]
    rows += [dict(id=f'holdout-negative-{i + 1:02d}', category=category, kind='no_send', text=text,
                  expected_effect=None, expected_sends=0, variant='additional_unseen_non_command')
             for i, (category, text) in enumerate(negatives)]
    return rows


if __name__ == '__main__':
    import sys
    path = Path(sys.argv[1])
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text('\n'.join(json.dumps(row, ensure_ascii=False) for row in cases()) + '\n')
    print('Additional frozen checks: 12 operation requests and 12 non-commands')
