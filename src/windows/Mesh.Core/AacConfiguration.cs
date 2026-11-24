namespace Mesh.Core;

public sealed record AacConfiguration(int SampleRate, int Channels)
{
    public static AacConfiguration Parse(ReadOnlySpan<byte> configuration)
    {
        if (configuration.Length < 2 || configuration.Length > 64 || configuration[0] >> 3 != 2)
            throw new InvalidDataException("The cast requires an AAC-LC audio configuration.");
        int[] rates = { 96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350 };
        var rateIndex = ((configuration[0] & 7) << 1) | (configuration[1] >> 7);
        var channels = (configuration[1] >> 3) & 15;
        if (rateIndex >= rates.Length || channels is < 1 or > 2 || rates[rateIndex] > 48000)
            throw new InvalidDataException("The cast audio format is not supported.");
        return new AacConfiguration(rates[rateIndex], channels);
    }
}
