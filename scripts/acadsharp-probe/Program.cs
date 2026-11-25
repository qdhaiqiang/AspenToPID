// Isolated compatibility probe; not used by the product or a DWG acceptance test.
using ACadSharp.Entities;
using ACadSharp.IO;

if (args.Length != 2)
    throw new ArgumentException("Expected an input DXF and an output directory");

var input = Path.GetFullPath(args[0]);
var directory = Path.GetFullPath(args[1]);
Directory.CreateDirectory(directory);
var direct = Path.Combine(directory, "direct.dxf");
var dwg = Path.Combine(directory, "intermediate.dwg");
var roundtrip = Path.Combine(directory, "roundtrip.dxf");
if (new[] { direct, dwg, roundtrip }.Any(File.Exists))
    throw new IOException("Output files already exist; choose a new directory");

var document = DxfReader.Read(input, (sender, notification) =>
    Console.WriteLine($"DXF {notification.NotificationType}: {notification.Message}"));
Console.WriteLine($"Read DXF: entities={document.Entities.Count}, version={document.Header.Version}");
foreach (var insert in document.Entities.OfType<Insert>())
    Console.WriteLine($"Read INSERT attributes={insert.Attributes.Count}");

DxfWriter.Write(direct, document);
DwgWriter.Write(dwg, document);
var reopened = DwgReader.Read(dwg);
Console.WriteLine($"Read DWG: entities={reopened.Entities.Count}, version={reopened.Header.Version}");
DxfWriter.Write(roundtrip, reopened);
Console.WriteLine("Wrote direct DXF, intermediate DWG, and DWG round-trip DXF");
