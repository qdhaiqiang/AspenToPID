// Controlled DXF→DWG export and DWG→DXF inspection projection.
// Reads {"base64": "<dxf>"} from stdin, writes JSON to stdout.
// The DWG is reopened and projected to DXF for an independent ezdxf check.
// This does not replace verification in a real AutoCAD installation.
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

static string[] AspenXdata(Entity entity)
{
    if (!entity.ExtendedData.ContainsKeyName("ASPEN_PID_P0")) return Array.Empty<string>();
    var records = entity.ExtendedData.Get("ASPEN_PID_P0").Records;
    if (records.Any(record => (int)record.Code != 1000 || record.RawValue is not string))
        throw new InvalidDataException("unsupported Aspen XDATA type");
    return records.Select(record => (string)record.RawValue).ToArray();
}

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

// Some ASCII DXFs are read with both an INSERT's internally owned terminator
// and its original SEQEND as a second model-space entity. Only the terminator
// proven to close that exact source ATTRIB sequence may be removed.
static Dictionary<string, string> InsertTerminators(byte[] bytes, Dictionary<string,string[]> owners)
{
    using var reader = new StringReader(Encoding.UTF8.GetString(bytes));
    string type = "", handle = "", current = "";
    var children = new List<string>();
    var ends = new Dictionary<string, string>();
    void Finish()
    {
        if (type == "INSERT") {
            current = handle;
            children.Clear();
        } else if (type == "ATTRIB" && current.Length > 0) {
            children.Add(handle);
        } else {
            if (type == "SEQEND" && owners.TryGetValue(current, out var expected)
                && children.Count > 0 && expected.SequenceEqual(children))
                ends.Add(handle, current);
            current = "";
        }
    }
    while (reader.ReadLine() is string key && reader.ReadLine() is string value) {
        switch (key.Trim()) {
            case "0": Finish(); type = value.Trim(); handle = ""; break;
            case "5": handle = value.Trim().ToUpperInvariant(); break;
        }
    }
    Finish();
    return ends;
}

try
{
    using var stdin = new StreamReader(Console.OpenStandardInput(), Encoding.UTF8);
    using var request = JsonDocument.Parse(stdin.ReadToEnd());
    var encoded = request.RootElement.GetProperty("base64").GetString()
        ?? throw new InvalidDataException("missing base64 payload");
    var dxfBytes = Convert.FromBase64String(encoded);
    if (dxfBytes.Length > 2 * 1024 * 1024) throw new InvalidDataException("CAD file too large");
    if (request.RootElement.TryGetProperty("operation", out var operation) && operation.GetString() == "read")
    {
        CadDocument read;
        using (var input = new MemoryStream(dxfBytes))
            read = DwgReader.Read(input, (_, _) => { });
        var xdata = new Dictionary<string, string[]>();
        foreach (var entity in read.Entities)
            xdata.Add(entity.Handle.ToString("X"), AspenXdata(entity));
        using var projectionStream = new MemoryStream();
        DxfWriter.Write(projectionStream, read);
        Reply(new { base64 = Convert.ToBase64String(projectionStream.ToArray()), entity_xdata = xdata });
        return;
    }

    CadDocument source;
    using (var dxfStream = new MemoryStream(dxfBytes))
        source = DxfReader.Read(dxfStream, (_, _) => { });

    // ACadSharp 3.8.35 reads DXF ATTRIBs as detached model-space entities.
    // Reattach only using explicit source-DXF ownership verified by ezdxf.
    var owners = request.RootElement.GetProperty("insert_owners")
        .Deserialize<Dictionary<string, string[]>>() ?? throw new InvalidDataException("missing INSERT ownership");
    var inserts = source.Entities.OfType<Insert>().ToDictionary(i => i.Handle.ToString("X"));
    var attributes = source.Entities.OfType<AttributeEntity>().ToDictionary(a => a.Handle.ToString("X"));
    var attributeHandles = owners.Values.SelectMany(x => x).ToArray();
    var attached = inserts.Values.SelectMany(i => i.Attributes)
        .Select(a => a.Handle.ToString("X")).ToArray();
    if (!owners.Keys.ToHashSet().SetEquals(inserts.Keys)
        || attributeHandles.Distinct().Count() != attributeHandles.Length
        || attached.Intersect(attributes.Keys).Any()
        || !attributeHandles.ToHashSet().SetEquals(attributes.Keys.Concat(attached)))
        throw new InvalidDataException("inconsistent INSERT ownership");
    foreach (var (insertHandle, handles) in owners)
    {
        // Multi-layout DXFs can arrive with ATTRIBs already attached. Verify
        // the exact owning insert and order before leaving them in place.
        var insert = inserts[insertHandle];
        if (insert.Attributes.Count > 0)
        {
            if (!handles.SequenceEqual(insert.Attributes.Select(a => a.Handle.ToString("X"))))
                throw new InvalidDataException("incorrect attached attribute ownership");
            continue;
        }
        foreach (var handle in handles)
        {
            var attribute = attributes[handle];
            if (!source.Entities.Remove(attribute)) throw new InvalidDataException("attribute detach failed");
            insert.Attributes.Add(attribute);
        }
    }

    var terminators = source.Entities.OfType<Seqend>().ToArray();
    if (terminators.Length > 0)
    {
        var verifiedEnds = InsertTerminators(dxfBytes, owners);
        foreach (var end in terminators)
            if (!verifiedEnds.TryGetValue(end.Handle.ToString("X"), out var owner)
                || inserts[owner].Attributes.Seqend is null || !source.Entities.Remove(end))
                throw new InvalidDataException("unverified detached SEQEND");
    }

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

    var reopenedInserts = reopened.Entities.OfType<Insert>().ToDictionary(i => i.Handle.ToString("X"));
    if (!reopenedInserts.Keys.ToHashSet().SetEquals(inserts.Keys))
        throw new InvalidDataException("DWG INSERT identity mismatch");
    var entityXdata = new Dictionary<string, string[]>();
    foreach (var entity in reopened.Entities)
    {
        var data = AspenXdata(entity);
        entityXdata.Add(entity.Handle.ToString("X"), data);
    }
    byte[] projection;
    using (var dxfProjection = new MemoryStream())
    {
        DxfWriter.Write(dxfProjection, reopened);
        projection = dxfProjection.ToArray();
    }

    Reply(new
    {
        base64 = Convert.ToBase64String(dwgBytes),
        dwg_version = reopened.Header.Version.ToString(),
        entities = reopenedCounts.Values.Sum(),
        texts = sourceTexts.Count,
        roundtrip_dxf = Convert.ToBase64String(projection),
        entity_xdata = entityXdata,
        converter = "ACadSharp 3.8.35",
    });
}
catch (Exception error)
{
    Reply(new { error = $"DWG 转换失败：{error.GetType().Name}" });
}
