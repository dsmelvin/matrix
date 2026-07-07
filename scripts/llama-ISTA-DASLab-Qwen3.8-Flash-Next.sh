#!/bin/sh

HOST_MODE=""
QUANT=""
REPO="ISTA-DASLab/Qwen3.8-Flash-Next-GSQ-RCO-GGUF"
VISION_MODE=""

# Parse any command-line arguments first
for arg in "$@"; do
  case "$arg" in
    local)
      HOST_MODE="local"
      ;;
    remote)
      HOST_MODE="remote"
      ;;
    vision|vis)
      VISION_MODE="on"
      ;;
    novision|novis)
      VISION_MODE="off"
      ;;
    1|IQ3_XXS|iq3_xxs)
      QUANT="IQ3_XXS"
      ;;
    2|IQ3_S|iq3_s)
      QUANT="IQ3_S"
      ;;
    *)
      echo "Usage: $0 [1|2 | IQ3_XXS|IQ3_S] [local|remote] [vision|novision]"
      exit 1
      ;;
  esac
done

# 1. Prompt for model quantization if not provided
if [ -z "$QUANT" ]; then
  echo "Select a Qwen3.8-Flash-Next GSQ-RCO build to run:"
  echo "  1) GSQ-RCO-IQ3_XXS  (High Quality: ~47 GB active - Default)"
  echo "  2) GSQ-RCO-IQ3_S    (Highest Quality: ~54.8 GB active, tight RAM/VRAM fit)"
  printf "Enter choice [1-2] (default 1): "
  read -r model_choice

  case "$model_choice" in
    ""|1)
      QUANT="IQ3_XXS"
      ;;
    2)
      QUANT="IQ3_S"
      ;;
    *)
      echo "Invalid selection. Exiting."
      exit 1
      ;;
  esac
fi

# 2. Prompt for Vision (multimodal projector) toggle if not provided
if [ -z "$VISION_MODE" ]; then
  echo ""
  echo "Enable Vision (mmproj-BF16, uses ~1.2 GB extra VRAM)?"
  echo "  1) Off (Text only, faster / more VRAM for experts - Default)"
  echo "  2) On  (Multimodal image input enabled)"
  printf "Enter choice [1-2] (default 1): "
  read -r vision_choice

  case "$vision_choice" in
    ""|1) VISION_MODE="off" ;;
    2) VISION_MODE="on" ;;
    *)
      echo "Invalid selection. Exiting."
      exit 1
      ;;
  esac
fi

# 3. Prompt for network binding (local vs remote) if not provided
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

# Set CPU MoE layer offload count based on quant weight size and vision mode
if [ "$QUANT" = "IQ3_S" ]; then
  CPU_MOE_LAYERS=40
else
  CPU_MOE_LAYERS=38
fi

echo ""
if [ "$VISION_MODE" = "on" ]; then
  echo "Downloading/verifying ${REPO} (${QUANT} + mmproj)..."
  hf download "$REPO" --include "${QUANT}/*" --include "mmproj-Qwen3.8-Flash-Next-BF16.gguf"
  CPU_MOE_LAYERS=$((CPU_MOE_LAYERS + 2))
else
  echo "Downloading/verifying ${REPO} (${QUANT})..."
  hf download "$REPO" --include "${QUANT}/*"
fi

REPO_CACHE_NAME=$(printf '%s' "$REPO" | sed 's|/|--|g')
SNAP_DIR=$(ls -d "${HF_HUB_CACHE:-${HF_HOME:-$HOME/.cache/huggingface}/hub}/models--${REPO_CACHE_NAME}/snapshots/"* | tail -n 1)

VISION_ARGS=""
if [ "$VISION_MODE" = "on" ]; then
  VISION_ARGS="--mmproj $SNAP_DIR/mmproj-Qwen3.8-Flash-Next-BF16.gguf --image-min-tokens 1024"
fi

echo "Starting Qwen3.8-Flash-Next-GSQ-RCO-${QUANT} (vision=${VISION_MODE}, n-cpu-moe=${CPU_MOE_LAYERS}, ${HOST_MODE})..."

llama-server \
  -m "$SNAP_DIR/${QUANT}/Qwen3.8-Flash-Next-GSQ-RCO-${QUANT}-00001-of-00002.gguf" `# Path to shard 1 of the selected GGUF model (llama-server automatically loads shard 2 containing the n-gram table)` \
  $VISION_ARGS `# Load BF16 vision projector and set 1024 min image tokens only when vision=on` \
  -ngl 99 `# Offload up to 99 layers onto GPU VRAM (places all attention, SSM, and shared layers in VRAM)` \
  --fit off `# Disable automatic memory-fit planner so manual --n-cpu-moe placement is respected` \
  --n-cpu-moe "$CPU_MOE_LAYERS" `# Keep routed MoE expert weights in system RAM (38/40 for IQ3_XXS; 40/42 for IQ3_S) to fit 16 GB VRAM` \
  -ot "per_layer_token_embd=CPU,ple_ngram_embd=CPU" `# Keep per-layer token and n-gram embeddings on CPU/RAM rather than VRAM` \
  --load-mode mmap `# Memory-map the model files directly from disk instead of copying the 28.8 GB n-gram shard into RAM` \
  --lazy-mode on `# Page in memory-mapped weights on demand rather than faulting all shards at startup` \
  -c 131072 `# Set maximum context window size to 131,072 tokens (128k)` \
  -fa on `# Enable Flash Attention to speed up processing and reduce KV cache memory on long contexts` \
  -ctk q8_0 `# Quantize KV cache Keys to 8-bit (q8_0) to cut KV cache VRAM usage roughly in half` \
  -ctv q8_0 `# Quantize KV cache Values to 8-bit (q8_0) to further reduce VRAM usage` \
  --jinja `# Use the Jinja template engine to apply the chat template embedded in the GGUF file` \
  --temp 1.0 `# Set sampling temperature to 1.0 (unscaled probability distribution)` \
  --top-p 0.95 `# Enable nucleus filtering to keep only the top tokens comprising 95% of probability mass` \
  --top-k 20 `# Restrict token sampling pool to the top 20 most likely next tokens` \
  --min-p 0.0 `# Disable min-p probability cutoff filtering` \
  $HOST_ARGS `# Bind to 0.0.0.0 only when "remote" is selected; otherwise use default localhost` \
  --port 9931 `# Listen for OpenAI-compatible API and Web UI requests on TCP port 9931` \
  --reasoning on `# Enable reasoning/thinking output in chat responses` \
  --reasoning-effort xhigh `# Set reasoning effort level passed to the chat template to xhigh`

