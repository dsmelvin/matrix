#!/bin/sh

HOST_MODE=""

# Parse command-line argument if provided
case "$1" in
  "")
    ;;
  1|local)
    HOST_MODE="local"
    ;;
  2|remote)
    HOST_MODE="remote"
    ;;
  *)
    echo "Usage: $0 [1|2 | local|remote]"
    exit 1
    ;;
esac

# Prompt for network access if not passed as an argument
if [ -z "$HOST_MODE" ]; then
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
echo "Starting Inkling-2-Mini-UD-IQ4_XS (${HOST_MODE})..."

hf download hf://unsloth/Inkling-2-Mini-GGUF/Inkling-2-Mini-UD-IQ4_XS.gguf

llama-server \
  -ngl 99 `# Offload up to 99 layers onto GPU VRAM (effectively all dense/attention layers)` \
  --n-cpu-moe 8 `# Keep MoE expert weights for the first 8 layers in system RAM (CPU) to save VRAM` \
  -c 131072 `# Set maximum context window size to 131,072 tokens (128k)` \
  -fa on `# Enable Flash Attention to speed up processing and reduce memory use on long contexts` \
  -ctk q8_0 `# Quantize KV cache Keys to 8-bit (q8_0) to cut KV cache VRAM usage roughly in half` \
  -ctv q8_0 `# Quantize KV cache Values to 8-bit (q8_0) to further reduce VRAM usage` \
  --jinja `# Use the Jinja template engine to apply the chat template embedded in the GGUF file` \
  --temp 1.0 `# Set temperature to 1.0 (unmodified model probability distribution)` \
  --top-p 1.0 `# Disable top-p (nucleus) filtering so all probability mass is kept` \
  --top-k 0 `# Disable top-k filtering (0 = no limit on candidate tokens)` \
  --min-p 0.0 `# Disable min-p probability cutoff filtering` \
  $HOST_ARGS `# Bind to 0.0.0.0 only when "remote" is selected; otherwise use default localhost` \
  --port 9931 `# Listen for API and Web UI requests on TCP port 9931` \
  --reasoning on `# Use reasoning/thinking in the chat ('on', 'off', or 'auto', default:'auto' (detect from template))` \
  --reasoning-effort high `# reasoning effort level given to the chat template: 'default' to keep the template default, or a level such as 'minimal', 'low', 'medium', 'high', 'xhigh' or 'max' (default: default)`

