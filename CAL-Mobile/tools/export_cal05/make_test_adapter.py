#!/usr/bin/env python3
"""
Cria um adaptador LoRA de TESTE com a MESMA configuração do notebook do CAL 0.5
(r=16, alpha=32, dropout 0.05, q/k/v/o/gate/up/down_proj) sobre Qwen3-1.7B-Base,
com pesos pequenos e aleatórios (semente fixa).

SERVE SÓ PARA TESTAR O PIPELINE (fusão -> GGUF -> Q4_K_M -> inferência) quando os
arquivos reais best_adapter/final_adapter não estão disponíveis. NÃO É O CAL 0.5:
não contém nada do treinamento; o modelo resultante se comporta como a base.
"""
import argparse
import json
import os

import torch
from peft import LoraConfig, get_peft_model
from transformers import AutoModelForCausalLM, AutoTokenizer


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", default="Qwen/Qwen3-1.7B-Base")
    ap.add_argument("--out", default="ADAPTADOR_DE_TESTE_nao_e_o_CAL05")
    ap.add_argument("--scale", type=float, default=1e-3)
    args = ap.parse_args()
    torch.manual_seed(1234)
    model = AutoModelForCausalLM.from_pretrained(args.base, torch_dtype=torch.bfloat16, low_cpu_mem_usage=True)
    cfg = LoraConfig(r=16, lora_alpha=32, lora_dropout=0.05, bias="none", task_type="CAUSAL_LM",
                     target_modules=["q_proj", "k_proj", "v_proj", "o_proj", "gate_proj", "up_proj", "down_proj"])
    peft = get_peft_model(model, cfg)
    with torch.no_grad():
        for n, p in peft.named_parameters():
            if "lora_B" in n:
                p.normal_(0.0, args.scale)
    peft.save_pretrained(args.out, safe_serialization=True)
    AutoTokenizer.from_pretrained(args.base).save_pretrained(args.out)
    json.dump({"test_adapter": True, "aviso": "adaptador aleatório de teste; não é o CAL 0.5",
               "base": args.base, "strategy": "random_lora_for_pipeline_test", "completed": True},
              open(os.path.join(args.out, "cal05_meta.json"), "w"), indent=2, ensure_ascii=False)
    print("adaptador de teste salvo em", args.out)


if __name__ == "__main__":
    main()
