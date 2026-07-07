#!/bin/sh
sudo sysctl iogpu.wired_limit_mb=20480

llama-server \
  -ngl 99 `# Offload up to 99 model layers to GPU VRAM (effectively all layers)` \
  -c 262144 `# Set the total context window size to 262,144 tokens (256k context)` \
  -ctk q8_0 `# Quantize the Key (K) cache to 8-bit (q8_0) to cut VRAM usage` \
  -ctv q8_0 `# Quantize the Value (V) cache to 8-bit (q8_0) to cut VRAM usage` \
  -fa on `# Enable Flash Attention to speed up processing and reduce memory overhead at long contexts` \
  --no-warmup `# Skip the initial dummy generation run at startup so the server becomes ready immediately` \
  --reasoning on `# Use reasoning/thinking in the chat ('on', 'off', or 'auto', default:'auto' (detect from template))` \
  --reasoning-effort xhigh `# reasoning effort level given to the chat template: 'default' to keep the template default, or a level such as 'minimal', 'low', 'medium', 'high', 'xhigh' or 'max' (default: default)`

