"""Bounded synthetic benchmark must never execute model-requested arbitrary tools."""
import json
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parent.parent / 'scripts'))
import benchmark_agent as bench


class AgentBenchmarkTest(unittest.TestCase):
    def setUp(self):
        self.case = {'id':'synthetic-only','units':[]}
        self.config = {'endpoint':'http://127.0.0.1/chat/completions','model':'mock','key':'unused'}

    def test_direct_response_and_code_fence(self):
        response={'choices':[{'message':{'content':'```json\n{"codes": []}\n```'}}],
                  'usage':{'prompt_tokens':10,'completion_tokens':3}}
        with patch.object(bench,'call_api',return_value=response):
            result=bench.run_http(self.config,self.case,{},'http-single',[])
        self.assertTrue(result['correct'])
        self.assertEqual({'input':10,'output':3},result['tokens'])
        self.assertEqual(1,result['provider_calls'])

    def test_tool_loop_requires_the_named_case_and_deterministic_tool(self):
        call={'id':'call-1','function':{'name':bench.TOOL,'arguments':json.dumps({'case_id':'synthetic-only'})}}
        first={'choices':[{'message':{'role':'assistant','content':None,'tool_calls':[call]}}]}
        last={'choices':[{'message':{'role':'assistant','content':'{"codes":[]}'}}]}
        with patch.object(bench,'call_api',side_effect=[first,last]), patch.object(bench.subprocess,'check_output',return_value='{"codes":[]}') as checker:
            result=bench.run_http(self.config,self.case,{},'http-tool-loop',[])
        self.assertTrue(result['correct'])
        self.assertEqual(1,result['tool_calls'])
        checker.assert_called_once()
        call['function']['arguments']=json.dumps({'case_id':'not-synthetic'})
        with patch.object(bench,'call_api',return_value=first), patch.object(bench.subprocess,'check_output') as checker:
            result=bench.run_http(self.config,self.case,{},'http-tool-loop',[])
        self.assertFalse(result['correct'])
        checker.assert_not_called()

    def test_tool_loop_does_not_claim_a_tool_was_used_when_skipped(self):
        response={'choices':[{'message':{'content':'{"codes":[]}'}}]}
        with patch.object(bench,'call_api',return_value=response):
            result=bench.run_http(self.config,self.case,{},'http-tool-loop',[])
        self.assertFalse(result['correct'])
        self.assertEqual(0,result['tool_calls'])


if __name__=='__main__':
    unittest.main()
