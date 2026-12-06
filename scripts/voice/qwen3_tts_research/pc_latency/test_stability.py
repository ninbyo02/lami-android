import unittest
from stability import context_budget,next_messages,compact_turn

class StabilityTests(unittest.TestCase):
    def test_history_is_exact_and_not_mutated(self):
        history=[{'role':'user','content':'前の質問'},{'role':'assistant','content':'実際の応答。'}]
        values=next_messages('システム',history,'次の質問')
        self.assertEqual(values[1:3],history)
        values[1]['content']='変更'
        self.assertEqual(history[0]['content'],'前の質問')
        self.assertEqual(values[-1],{'role':'user','content':'次の質問'})

    def test_budget_rejects_overflow_instead_of_trimming(self):
        messages=[{'role':'user','content':'あ'*100}]
        self.assertEqual(context_budget(messages,10,1000),502)
        with self.assertRaises(ValueError):context_budget(messages,10,501)
        self.assertEqual(messages[0]['content'],'あ'*100)

    def test_summary_keeps_actual_overlap_separate_from_audio(self):
        row=dict(status='passed',output_dir='out',playout=dict(audio_seconds=120,first_pcm_ms=200,first_playback_ms=300,underrun_count=0),
            pulse_null=dict(first_server_started_ms=302,recovered_underrun_count=0),
            llm_request_active_overlap_with_tts_ms=5000,llm_request_active_overlap_with_playback_ms=4900,
            llm=dict(completed_ns=6000,request_ns=1000,terminal={'done_reason':'stop'}),
            tts=[dict(eos_reached=True,pcm_before_eos=True,approximate_codebooks=0,decoder_state={},cp_graph_replays_total=100)],
            audio={},llm_reader_blocked_ms=0,source_generation_rtf=.95)
        summary=compact_turn(row,'test')
        self.assertEqual(summary['audio_seconds'],120)
        self.assertEqual(summary['llm_request_active_overlap_with_playback_ms'],4900)
        self.assertEqual(summary['llm_completed_ns'],6000)

if __name__=='__main__':unittest.main()
