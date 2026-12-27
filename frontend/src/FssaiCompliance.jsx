import React, { useEffect, useState } from "react";
import API_BASE_URL from "./api";

const COLOURS = { COMPLIANT: "#15803d", "NON-COMPLIANT": "#b91c1c", REVIEW: "#b45309" };
const COLUMNS = [
  ["parameter", "Parameter"], ["actualValue", "Actual value"], ["permittedLimit", "Permitted limit"],
  ["unit", "Unit"], ["status", "Status"], ["reference", "Regulation reference"], ["explanation", "Explanation"],
];

export default function FssaiCompliance({ onNavigate }) {
  const [categories, setCategories] = useState([]);
  const [category, setCategory] = useState("");
  const [file, setFile] = useState(null);
  const [report, setReport] = useState(null);
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    fetch(`${API_BASE_URL}/api/fssai/categories`)
      .then((r) => (r.ok ? r.json() : Promise.reject()))
      .then(setCategories)
      .catch(() => setError("FSSAI service is unavailable."));
  }, []);

  const validate = async () => {
    setBusy(true);
    setError("");
    setReport(null);
    const body = new FormData();
    body.append("file", file);
    if (category) body.append("category", category);
    try {
      const response = await fetch(`${API_BASE_URL}/api/fssai/validate`, { method: "POST", body });
      const data = await response.json();
      if (!response.ok) throw new Error(data.message);
      setReport(data);
    } catch (e) {
      setError(e.message || "Validation failed.");
    } finally {
      setBusy(false);
    }
  };

  const download = () => {
    const cell = (v) => {
      const s = String(v ?? "");
      return `"${(/^[=+\-@]/.test(s) ? "'" + s : s).replace(/"/g, '""')}"`;
    };
    const lines = [
      ["FSSAI compliance report", report.fileName],
      ["Category", report.category],
      ["Overall", report.overallStatus],
      ["SHA-256", report.sha256],
      ["Not assessed", report.notAssessed.join("; ")],
      [],
      [...COLUMNS.map((c) => c[1]), "Source", "Last verified"],
      ...report.parameters.map((p) => [...COLUMNS.map((c) => p[c[0]]), p.sourceUrl, p.lastVerified]),
    ];
    const url = URL.createObjectURL(
      new Blob(["\ufeff" + lines.map((l) => l.map(cell).join(",")).join("\r\n")], { type: "text/csv" })
    );
    const a = document.createElement("a");
    a.href = url;
    a.download = "fssai-compliance-report.csv";
    a.click();
    URL.revokeObjectURL(url);
  };

  const card = { background: "#fff", borderRadius: 14, padding: 20, marginBottom: 16, color: "#1f2937" };
  const border = { border: "1px solid #e5e7eb", padding: 8, textAlign: "left", verticalAlign: "top" };

  return (
    <div style={{ padding: 24, maxWidth: 1200, margin: "0 auto" }}>
      <button onClick={() => onNavigate("dashboard")}>← Dashboard</button>
      <h1>FSSAI Food Compliance</h1>

      <div style={card}>
        <p>For food certificates only. Supported products are listed below.</p>
        <select value={category} onChange={(e) => setCategory(e.target.value)}>
          <option value="">Identify automatically</option>
          {categories.map((c) => <option key={c} value={c}>{c}</option>)}
        </select>{" "}
        <input type="file" accept="application/pdf" onChange={(e) => setFile(e.target.files[0] || null)} />
        <button onClick={validate} disabled={!file || busy}>{busy ? "Checking…" : "Check compliance"}</button>
        {error && <p style={{ color: COLOURS["NON-COMPLIANT"] }}>{error}</p>}
      </div>

      {report && (
        <div style={card}>
          <h2 style={{ color: COLOURS[report.overallStatus] }}>{report.overallStatus}</h2>
          <p>
            {report.category} · Compliant {report.compliantCount} · Non-compliant {report.nonCompliantCount} ·
            Review {report.reviewCount}
          </p>
          {report.message && <p>{report.message}</p>}
          <p>Not assessed: {report.notAssessed.join(", ")}.</p>
          <button onClick={download}>Download report (CSV)</button>
          <div style={{ overflowX: "auto", marginTop: 12 }}>
            <table style={{ borderCollapse: "collapse", width: "100%", fontSize: 14 }}>
              <thead>
                <tr>{COLUMNS.map(([k, label]) => <th key={k} style={border}>{label}</th>)}</tr>
              </thead>
              <tbody>
                {report.parameters.map((p, i) => (
                  <tr key={i}>
                    {COLUMNS.map(([k]) => (
                      <td key={k} style={{ ...border, color: k === "status" ? COLOURS[p.status] : undefined }}>
                        {k === "reference" && p.sourceUrl
                          ? <a href={p.sourceUrl} target="_blank" rel="noreferrer">{p[k]}</a>
                          : p[k]}
                      </td>
                    ))}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}
    </div>
  );
}