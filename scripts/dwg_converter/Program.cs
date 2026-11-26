// One-way DXF→DWG conversion worker for the controlled export pipeline.
// Reads {"base64": "<dxf>"} from stdin, writes JSON to stdout.
// The DWG is reopened and compared against the source DXF (entity type
// counts and all text values); a mismatch is reported as an error so the
// server never delivers an unverified file. This does not replace
// verification in a real AutoCAD installation.
using System.Text;
using System.Text.Json;
using ACadSharp;
using ACadSharp.Entities;
using ACadSharp.IO;

static void Reply(object payload) =>
    Console.WriteLine(JsonSerializer.Serialize(payload));

static Dictionary<string, int> TypeCounts(CadDocument doc) =>
    doc.Entities.GroupBy(e => e.GetType().Name)
        .ToDictionary(g => g.Key, g => g.Count());

static List<string> Texts(CadDocument doc)
{
    var texts = new List<string>();
    foreach (var entity in doc.Entities)
    {
        switch (entity)
        {
            case TextEntity text:
                texts.Add(text.Value ?? string.Empty);
                break;
            case MText mtext:
                texts.Add(mtext.Value ?? string.Empty);
                break;
            case Insert insert:
                texts.AddRange(insert.Attributes.Select(a => a.Value ?? string.Empty));
                break;
        }
    }
    texts.Sort(StringComparer.Ordinal);
    return texts;
}

try
{
    using var stdin = new StreamReader(Console.OpenStandardInput(), Encoding.UTF8);
    using var request = JsonDocument.Parse(stdin.ReadToEnd());
    var encoded = request.RootElement.GetProperty("base64").GetString()
        ?? throw new InvalidDataException("missing base64 payload");
    var dxfBytes = Convert.FromBase64String(encoded);

    CadDocument source;
    using (var dxfStream = new MemoryStream(dxfBytes))
        source = DxfReader.Read(dxfStream, (_, _) => { });

    byte[] dwgBytes;
    using (var dwgStream = new MemoryStream())
    {
        DwgWriter.Write(dwgStream, source);
        dwgBytes = dwgStream.ToArray();
    }

    CadDocument reopened;
    using (var verifyStream = new MemoryStream(dwgBytes))
        reopened = DwgReader.Read(verifyStream, (_, _) => { });

    var sourceCounts = TypeCounts(source);
    var reopenedCounts = TypeCounts(reopened);
    var sourceTexts = Texts(source);
    var reopenedTexts = Texts(reopened);
    var countsMatch = sourceCounts.Count == reopenedCounts.Count
        && sourceCounts.All(pair => reopenedCounts.TryGetValue(pair.Key, out var n) && n == pair.Value);
    var textsMatch = sourceTexts.SequenceEqual(reopenedTexts);
    if (!countsMatch || !textsMatch)
    {
        Reply(new
        {
            error = "DWG 回读校验失败：转换后实体或文字与源 DXF 不一致，未交付文件",
            source_counts = sourceCounts,
            dwg_counts = reopenedCounts,
            source_texts = sourceTexts.Count,
            dwg_texts = reopenedTexts.Count,
        });
        return;
    }

    Reply(new
    {
        base64 = Convert.ToBase64String(dwgBytes),
        dwg_version = reopened.Header.Version.ToString(),
        entities = reopenedCounts.Values.Sum(),
        texts = sourceTexts.Count,
        verified = true,
        converter = "ACadSharp 3.8.35",
    });
}
catch (Exception error)
{
    Reply(new { error = $"DWG 转换失败：{error.GetType().Name}" });
}
