// Experimental compatibility probe only; never used for product DWG export.
using ACadSharp.Entities;
using ACadSharp.IO;
using System.Text.Json;

if (args.Length != 3) throw new ArgumentException("Expected input DXF, explicit handle mapping, output directory");
var owners = JsonSerializer.Deserialize<Dictionary<string, string[]>>(File.ReadAllText(args[1]))
    ?? throw new InvalidDataException("Missing handle mapping");
var doc = DxfReader.Read(args[0]);
var inserts = doc.Entities.OfType<Insert>().ToDictionary(i => i.Handle.ToString("X"));
var attributes = doc.Entities.OfType<AttributeEntity>().ToDictionary(a => a.Handle.ToString("X"));
if (!owners.Keys.ToHashSet().SetEquals(inserts.Keys) || inserts.Values.Any(i => i.Attributes.Count != 0))
    throw new InvalidDataException("Unexpected inserts or pre-attached attributes");
var handles = owners.Values.SelectMany(x => x).ToArray();
if (handles.Distinct().Count() != handles.Length || !handles.ToHashSet().SetEquals(attributes.Keys))
    throw new InvalidDataException("Missing, duplicate or unexpected attribute handles");
var output = Path.GetFullPath(args[2]);
Directory.CreateDirectory(output);
var direct = Path.Combine(output, "direct.dxf");
var dwg = Path.Combine(output, "result.dwg");
var roundtrip = Path.Combine(output, "roundtrip.dxf");
if (new[] { direct, dwg, roundtrip }.Any(File.Exists)) throw new IOException("Output already exists");
foreach (var (id, ids) in owners)
    foreach (var idAttribute in ids)
    {
        var attribute = attributes[idAttribute];
        if (!doc.Entities.Remove(attribute)) throw new InvalidDataException("Attribute could not be detached");
        inserts[id].Attributes.Add(attribute);
    }
DxfWriter.Write(direct, doc);
DwgWriter.Write(dwg, doc);
var reopened = DwgReader.Read(dwg);
foreach (var insert in reopened.Entities.OfType<Insert>())
    Console.WriteLine($"INSERT {insert.Handle:X}: {insert.Attributes.Count} attributes");
DxfWriter.Write(roundtrip, reopened);
Console.WriteLine("Experimental files created; independently verify geometry, attributes, metadata and compatibility.");
