"""Explicit request-local buffering and bounded model retention for PC speech."""
from copy import copy

def add_policy_arguments(parser):
    parser.add_argument('--startup-policy', choices=('fixed', 'token-budget'), default='fixed')
    parser.add_argument('--long-response-tokens', type=int, default=512)
    parser.add_argument('--long-startup-ms', type=int, default=960)
    parser.add_argument('--llm-keep-alive-seconds', type=int, default=120)

def validate_policy_arguments(args):
    if args.startup_policy not in ('fixed', 'token-budget'):
        raise ValueError('Unsupported startup policy')
    if not 60 <= args.llm_keep_alive_seconds <= 1800:
        raise ValueError('LLM keepalive must be 60..1800 seconds')
    if not 1 <= args.long_response_tokens <= 8192:
        raise ValueError('Long-response threshold must be 1..8192 tokens')
    if not 0 <= args.long_startup_ms <= 2000:
        raise ValueError('Long-response startup must be 0..2000 ms')
    if not 0 <= args.startup_ms <= args.pcm_capacity_ms:
        raise ValueError('Startup reserve must fit the PCM capacity')
    if args.startup_policy == 'token-budget' and args.long_startup_ms > args.pcm_capacity_ms:
        raise ValueError('Long-response reserve must fit the PCM capacity')

def request_policy(args, max_tokens):
    validate_policy_arguments(args)
    if type(max_tokens) is not int or max_tokens < 1:
        raise ValueError('An explicit positive response token budget is required')
    long_response = args.startup_policy == 'token-budget' and max_tokens >= args.long_response_tokens
    selected = max(args.startup_ms, args.long_startup_ms) if long_response else args.startup_ms
    request_args = copy(args)
    request_args.startup_ms = selected
    decision = dict(policy=args.startup_policy, response_max_tokens=max_tokens,
        requested_startup_ms=args.startup_ms, effective_startup_ms=selected,
        long_response_selected=long_response, long_response_tokens=args.long_response_tokens,
        long_startup_ms=args.long_startup_ms, llm_keep_alive_seconds=args.llm_keep_alive_seconds,
        scope='Explicit token-budget policy; not prediction of actual answer length or a guarantee under arbitrary GPU load')
    return request_args, decision

def keepalive_value(args):
    validate_policy_arguments(args)
    return str(args.llm_keep_alive_seconds)+'s'
