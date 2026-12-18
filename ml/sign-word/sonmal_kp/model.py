import torch
from torch import nn

from .preprocess import F, T


class SignGRU(nn.Module):
    """양방향 GRU 2층 + mean/max pooling. 입력 [B, 48, 323] → logits [B, V]."""

    def __init__(self, V: int, F_in: int = F, H: int = 128):
        super().__init__()
        self.proj = nn.Sequential(nn.Linear(F_in, 256), nn.LayerNorm(256), nn.GELU(), nn.Dropout(0.2))
        self.gru = nn.GRU(256, H, num_layers=2, batch_first=True, bidirectional=True, dropout=0.2)
        self.head = nn.Sequential(nn.Dropout(0.3), nn.Linear(4 * H, V))

    def forward(self, kp):
        o, _ = self.gru(self.proj(kp))
        return self.head(torch.cat([o.mean(1), o.amax(1)], -1))


def export_onnx(model: nn.Module, path: str) -> None:
    model.eval()
    torch.onnx.export(
        model, torch.zeros(1, T, F), path,
        input_names=["kp"], output_names=["logits"], opset_version=17, dynamo=False,
    )
