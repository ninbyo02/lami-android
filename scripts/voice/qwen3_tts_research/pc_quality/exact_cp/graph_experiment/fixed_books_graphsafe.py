"""Isolated original-weight CP loop; no global patches and no precision changes."""
from __future__ import annotations
import torch
from transformers import DynamicCache
from transformers.generation import GenerateDecoderOnlyOutput, LogitsProcessorList

class FixedBookGenerator:
    """Pinned CP contract: one 2-position prompt, 15 original sampled codebooks.

    Keep actual HF logits processors, GPU multinomial and dynamic cache. Only
    remove general generation setup inside the loop, stop-condition GPU syncs,
    and unused hidden-state tuple retention. Speech EOS belongs to the Talker.
    """
    def __init__(self, cp):
        self.cp = cp
        self.prepared = {}
        self.last_contract = None

    def __call__(self, *args, **kwargs):
        if args:
            raise ValueError("FixedBookGenerator accepts the original keyword CP contract only")
        initial = kwargs.get("inputs_embeds")
        if initial is None or initial.shape != (1, 2, self.cp.config.hidden_size):
            raise ValueError("Expected batch1, two original prefill embeddings")
        if initial.dtype != torch.float32 or initial.device.type != "cuda":
            raise ValueError("Only original PC GPU FP32 contract is supported")
        accepted = {"inputs_embeds", "max_new_tokens", "do_sample", "top_p", "top_k",
                    "temperature", "output_hidden_states", "return_dict_in_generate"}
        if set(kwargs) - accepted:
            raise ValueError("Unexpected generation arguments: " + str(set(kwargs) - accepted))
        key = tuple(sorted((k, v) for k, v in kwargs.items() if k != "inputs_embeds"))
        if key not in self.prepared:
            config, model_kwargs = self.cp._prepare_generation_config(None, **kwargs)
            if set(model_kwargs) - {"inputs_embeds", "output_hidden_states"}:
                raise ValueError("Unexpected prepared model arguments: " + str(model_kwargs.keys()))
            if (config.max_new_tokens != 15 or not config.do_sample or
                config.num_beams != 1 or config.num_return_sequences != 1 or
                config.eos_token_id is not None or not config.use_cache or
                config.repetition_penalty != 1.0 or config.top_k != 50 or
                config.top_p != 1.0 or config.temperature != 0.9):
                raise ValueError("Pinned original CP generation contract changed")
            self.last_contract = config.to_dict()
            self.cp._prepare_special_tokens(config, kwargs_has_attention_mask=False, device=initial.device)
            processors = self.cp._get_logits_processor(
                config, input_ids_seq_length=0, encoder_input_ids=None,
                prefix_allowed_tokens_fn=None, logits_processor=LogitsProcessorList(),
                device=initial.device, model_kwargs=model_kwargs)
            masks = [torch.zeros((1, 1, 2 if i == 0 else 1, i + 2), dtype=initial.dtype, device=initial.device) for i in range(15)]
            masks[0][0, 0, 0, 1] = torch.finfo(initial.dtype).min
            positions = [torch.arange(2, device=initial.device)] + [
                torch.tensor([i + 1], device=initial.device) for i in range(1, 15)]
            self.prepared[key] = processors, masks, positions
        processors, masks, positions = self.prepared[key]
        ids = torch.empty((1, 0), dtype=torch.long, device=initial.device)
        cache = DynamicCache(config=self.cp.config.get_text_config(decoder=True))
        for index in range(15):
            position = positions[index]
            output = self.cp(
                input_ids=None if index == 0 else ids[:, -1:],
                inputs_embeds=initial if index == 0 else None,
                attention_mask=masks[index], position_ids=position.unsqueeze(0),
                cache_position=position, past_key_values=cache, generation_steps=index,
                use_cache=True, output_hidden_states=False, output_attentions=False,
                return_dict=True)
            cache = output.past_key_values
            logits = output.logits[:, -1, :].to(copy=True, dtype=torch.float32, device=ids.device)
            scores = processors(ids, logits)
            probabilities = torch.nn.functional.softmax(scores, dim=-1)
            token = torch.multinomial(probabilities, num_samples=1).squeeze(1)
            ids = torch.cat([ids, token[:, None]], dim=-1)
        return GenerateDecoderOnlyOutput(sequences=ids, past_key_values=cache)
