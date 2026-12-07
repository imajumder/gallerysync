using QRCoder;

namespace GallerySync.Core;

/// <summary>
/// The QR image for a pairing payload, as PNG bytes. Kept out of the window so
/// it is testable without a UI: the window only turns these bytes into an image.
/// </summary>
public static class PairingQr
{
    /// <summary>Error correction Q is the usual choice for a short payload read by a phone camera.</summary>
    public static byte[] Png(PairingPayload payload, int pixelsPerModule = 10)
    {
        using var generator = new QRCodeGenerator();
        using var data = generator.CreateQrCode(payload.ToJson(), QRCodeGenerator.ECCLevel.Q);
        return new PngByteQRCode(data).GetGraphic(pixelsPerModule);
    }
}
