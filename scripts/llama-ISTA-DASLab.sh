#!/bin/sh

HOST_MODE=""
QUANT=""

# Parse any command-line arguments first
for arg in "$@"; do
  case "$arg" in
    local)
      HOST_MODE="local"
      ;;
    remote)
      HOST_MODE="remote"
      ;;
    1|IQ3_S|iq3_s)
      QUANT="IQ3_S"
      ;;
    2|Q3_K|q3_k)
      QUANT="Q3_K"
      ;;
    *)
      echo "Usage: $0 [1|2 | IQ3_S|Q3_K] [local|remote]"
      exit 1
      ;;
  esac
done

# 1. Prompt for model quantization if not provided
if [ -z "$QUANT" ]; then
  echo "Select a model to run:"
  echo "  1) Qwen4-35B-A3B-GSQ-RCO-IQ3_S   (Balanced)"
  echo "  2) Qwen4-35B-A3B-GSQ-RCO-Q3_K    (Highest Quality - Default)"
  printf "Enter choice [1-3] (default 3): "
  read -r model_choice

  case "$model_choice" in
    1) QUANT="IQ3_S" ;;
    ""|2) QUANT="Q3_K" ;;
    *)
      echo "Invalid selection. Exiting."
      exit 1
      ;;
  esac
fi

# 2. Prompt for network binding (local vs remote) if not provided
if [ -z "$HOST_MODE" ]; then
  echo ""
  echo "Select network access:"
  echo "  1) Local only (127.0.0.1 - Default)"
  echo "  2) Remote LAN (0.0.0.0)"
  printf "Enter choice [1-2] (default 1): "
  read -r host_choice

  case "$host_choice" in
    ""|1) HOST_MODE="local" ;;
    2) HOST_MODE="remote" ;;
    *)
      echo "Invalid selection. Exiting."
      exit 1
      ;;
  esac
fi

HOST_ARGS=""
if [ "$HOST_MODE" = "remote" ]; then
  HOST_ARGS="--host 0.0.0.0"
fi

echo ""
echo "Starting Qwen4-35B-A3B-GSQ-RCO-${QUANT} (${HOST_MODE})..."

hf download ISTA-DASLab/Qwen4-35B-A3B-GSQ-RCO-GGUF Qwen4-35B-A3B-GSQ-RCO-IQ3_S-00001-of-00002.gguf ngram/Qwen4-35B-A3B-ngram-Q8_0.gguf
hf download ISTA-DASLab/Qwen4-35B-A3B-GSQ-RCO-GGUF Qwen4-35B-A3B-GSQ-RCO-Q3_K-00001-of-00002.gguf ngram/Qwen4-35B-A3B-ngram-Q8_0.gguf

SNAP_DIR=$(ls -d "${HF_HUB_CACHE:-${HF_HOME:-$HOME/.cache/huggingface}/hub}"/models--ISTA-DASLab--Qwen4-35B-A3B-GSQ-RCO-GGUF/snapshots/* | tail -n 1)

llama-server \
  -m "$SNAP_DIR/Qwen4-35B-A3B-GSQ-RCO-${QUANT}-00001-of-00002.gguf" `# Path to the selected split GGUF model file (llama-server automatically loads part 2)` \
  --ple "$SNAP_DIR/ngram/Qwen4-35B-A3B-ngram-Q8_0.gguf" `# Path to the Per-Layer Embedding (PLE) / n-gram table GGUF file` \
  -ngl 99 `# Offload up to 99 layers onto GPU VRAM (effectively all standard/attention layers)` \
  --n-cpu-moe 8 `# Keep MoE expert FFN weights for the first 8 layers in system RAM (CPU) to save VRAM` \
  -ot per_layer_token_embd=CPU `# Override tensor placement to keep per-layer token embeddings in system RAM (CPU)` \
  --load-mode mmap `# Memory-map the model files directly from disk instead of copying everything into RAM first` \
  --lazy-mode on `# Load memory-mapped weights on demand as needed rather than faulting them all in at startup` \
  -c 131072 `# Set maximum context window size to 131,072 tokens (128k)` \
  -fa on `# Enable Flash Attention to speed up processing and reduce memory usage on long contexts` \
  -ctk q8_0 `# Quantize KV cache Keys to 8-bit (q8_0) to cut KV cache VRAM usage roughly in half` \
  -ctv q8_0 `# Quantize KV cache Values to 8-bit (q8_0) to further reduce VRAM usage` \
  --jinja `# Use the Jinja template engine to apply the chat template embedded in the GGUF file` \
  --temp 1.0 `# Set sampling temperature to 1.0 (unscaled probability distribution)` \
  --top-p 0.95 `# Enable nucleus filtering to keep only the top tokens comprising 95% of probability mass` \
  --top-k 20 `# Restrict token sampling pool to the top 20 most likely next tokens` \
  --min-p 0.0 `# Disable min-p probability cutoff filtering` \
  $HOST_ARGS `# Bind to 0.0.0.0 only when "remote" is selected; otherwise use default localhost` \
  --port 9931 `# Listen for OpenAI-compatible API and Web UI requests on TCP port 9931` \
  --reasoning on `# Use reasoning/thinking in the chat ('on', 'off', or 'auto', default:'auto' (detect from template))` \
  --reasoning-effort xhigh `# reasoning effort level given to the chat template: 'default' to keep the template default, or a level such as 'minimal', 'low', 'medium', 'high', 'xhigh' or 'max' (default: default)`

