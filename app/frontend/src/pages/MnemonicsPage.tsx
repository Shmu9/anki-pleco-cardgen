import { type FormEvent, type ReactNode, useEffect, useMemo, useState } from "react";
import { generateMnemonic, getMnemonicTemplates, updateMnemonicRun } from "../api";
import type { AuthUser, MnemonicRun, MnemonicTemplate } from "../types";

interface MnemonicsPageProps {
    user: AuthUser | null;
    token: string;
    selectedGlyph: string;
    onSignIn: () => void;
    onOpenGlyphDefinitions: (glyph: string) => void;
}

export function MnemonicsPage({ user, token, selectedGlyph, onSignIn, onOpenGlyphDefinitions }: MnemonicsPageProps) {
    const [glyph, setGlyph] = useState(selectedGlyph || "好");
    const [templates, setTemplates] = useState<MnemonicTemplate[]>([]);
    const [templateId, setTemplateId] = useState("scene");
    const [run, setRun] = useState<MnemonicRun | null>(null);
    const [mnemonicText, setMnemonicText] = useState("");
    const [message, setMessage] = useState("");
    const [busy, setBusy] = useState(false);
    const components = useMemo(() => run?.inputSnapshot.components ?? [], [run]);

    useEffect(() => {
        if (selectedGlyph) {
            setGlyph(selectedGlyph);
        }
    }, [selectedGlyph]);

    useEffect(() => {
        if (!token || !user) {
            setTemplates([]);
            return;
        }
        let isCurrent = true;
        getMnemonicTemplates(token)
            .then((payload) => {
                if (!isCurrent) {
                    return;
                }
                setTemplates(payload.templates);
                if (payload.templates.length && !payload.templates.some((template) => template.id === templateId)) {
                    setTemplateId(payload.templates[0].id);
                }
            })
            .catch((err: Error) => {
                if (isCurrent) {
                    setMessage(err.message);
                }
            });
        return () => {
            isCurrent = false;
        };
    }, [templateId, token, user]);

    const submitGenerate = async (event: FormEvent<HTMLFormElement>) => {
        event.preventDefault();
        if (!user || !token) {
            onSignIn();
            return;
        }
        const normalizedGlyph = glyph.trim();
        if (!normalizedGlyph) {
            setMessage("Glyph is required.");
            return;
        }
        setBusy(true);
        setMessage("");
        try {
            const nextRun = await generateMnemonic({ glyph: normalizedGlyph, templateId }, token);
            setRun(nextRun);
            setMnemonicText(nextRun.mnemonicText ?? "");
            setMessage(runMessage(nextRun));
        } catch (err) {
            setMessage(err instanceof Error ? err.message : "Mnemonic generation failed.");
        } finally {
            setBusy(false);
        }
    };

    const saveEdit = async () => {
        if (!run || !token || !mnemonicText.trim()) {
            return;
        }
        setBusy(true);
        setMessage("");
        try {
            const nextRun = await updateMnemonicRun(run.id, mnemonicText, token);
            setRun(nextRun);
            setMnemonicText(nextRun.mnemonicText ?? "");
            setMessage("Mnemonic saved.");
        } catch (err) {
            setMessage(err instanceof Error ? err.message : "Could not save mnemonic.");
        } finally {
            setBusy(false);
        }
    };

    return (
        <main className="page-content mnemonics-page">
            <section className="page-hero compact-hero">
                <div>
                    <p className="eyebrow">Mnemonic generator</p>
                    <h1>Generate a personalized glyph mnemonic.</h1>
                    <p>Use saved component meanings, a selected structure, and a reproducible prompt snapshot for each run.</p>
                </div>
                {!user ? (
                    <button className="primary-button" type="button" onClick={onSignIn}>
                        Sign in
                    </button>
                ) : null}
            </section>

            <section className="mnemonic-workspace">
                <form className="panel form-panel mnemonic-control-panel" onSubmit={submitGenerate}>
                    <div className="section-heading">
                        <h2>Input</h2>
                        <span>{user ? "Ready" : "Signed out"}</span>
                    </div>
                    <div className="mnemonic-input-row">
                        <label className="field glyph-input-field">
                            <span>Glyph</span>
                            <input value={glyph} onChange={(event) => setGlyph(event.target.value)} />
                        </label>
                        <label className="field">
                            <span>Structure</span>
                            <select value={templateId} onChange={(event) => setTemplateId(event.target.value)}>
                                {templates.length ? (
                                    templates.map((template) => (
                                        <option key={template.id} value={template.id}>
                                            {template.name}
                                        </option>
                                    ))
                                ) : (
                                    <option value="scene">Scene Story</option>
                                )}
                            </select>
                        </label>
                    </div>
                    <div className="form-actions">
                        <button className="primary-button" disabled={busy || !user} type="submit">
                            Generate
                        </button>
                    </div>
                    {message ? <p className="auth-message">{message}</p> : null}
                </form>

                <div className="panel mnemonic-editor-panel">
                    <div className="section-heading">
                        <h2>Mnemonic</h2>
                        <span>{run?.synthetic ? "Synthetic" : "Sourced"}</span>
                    </div>
                    <label className="field">
                        <span>Text</span>
                        <textarea
                            disabled={!run || busy}
                            placeholder="Generated mnemonic text will appear here"
                            value={mnemonicText}
                            onChange={(event) => setMnemonicText(event.target.value)}
                        />
                    </label>
                    <div className="mnemonic-markdown-preview" aria-label="Rendered mnemonic">
                        {mnemonicText.trim() ? <MarkdownText value={mnemonicText} /> : <p className="muted-copy">Markdown preview will appear here.</p>}
                    </div>
                    <div className="mnemonic-meta-row">
                        <span>{run ? `Run ${run.id.slice(0, 8)}` : "No run yet"}</span>
                        <span>{run ? templateName(templates, run.structureTemplateId) : "Scene Story"}</span>
                    </div>
                    <div className="form-actions">
                        <button className="primary-button" disabled={busy || !run || !mnemonicText.trim()} type="button" onClick={saveEdit}>
                            Save edit
                        </button>
                        {run?.status === "failed" ? <span className="status-pill danger">Generation failed</span> : null}
                        {run?.synthetic ? <span className="status-pill">Synthetic mnemonic</span> : null}
                    </div>
                </div>

                <div className="panel mnemonic-snapshot-panel">
                    <div className="section-heading">
                        <h2>Prompt inputs</h2>
                        <span>{components.length}</span>
                    </div>
                    {run ? (
                        <>
                            <div className="glyph-standard-definition-row">
                                <div>
                                    <strong>{run.glyph} target</strong>
                                    <span>{run.targetMeaning || "meaning unavailable"}</span>
                                </div>
                            </div>
                            <div className="mnemonic-component-list">
                                {components.map((component) => (
                                    <div className="mnemonic-component-row" key={`${component.glyph}-${component.position}-${component.depth}`}>
                                        <button className="queue-glyph component-glyph-button" type="button" onClick={() => onOpenGlyphDefinitions(component.glyph)}>
                                            {component.glyph}
                                        </button>
                                        <div>
                                            <strong>{component.meanings.map((meaning) => meaning.meaning).join(" / ")}</strong>
                                            <span>{componentSourceLabel(component)}</span>
                                        </div>
                                    </div>
                                ))}
                            </div>
                            <details className="prompt-details">
                                <summary>Prompt</summary>
                                <pre>{run.prompt}</pre>
                            </details>
                        </>
                    ) : (
                        <p className="muted-copy">Generate a run to inspect the component meaning snapshot.</p>
                    )}
                </div>
            </section>
        </main>
    );
}

function templateName(templates: MnemonicTemplate[], id: string) {
    return templates.find((template) => template.id === id)?.name ?? id;
}

function componentSourceLabel(component: NonNullable<MnemonicRun["inputSnapshot"]["components"]>[number]) {
    if (component.usedUserMeanings && component.usedStandardDefinition) {
        return "User meanings plus standard definition";
    }
    if (component.usedUserMeanings) {
        return "User meanings";
    }
    return "Standard definition";
}

function runMessage(run: MnemonicRun) {
    if (run.status === "failed") {
        return run.errorMessage ?? "Generation failed.";
    }
    return "Generated synthetic mnemonic.";
}

function MarkdownText({ value }: { value: string }) {
    const paragraphs = value
        .split(/\n{2,}/)
        .map((paragraph) => paragraph.trim())
        .filter(Boolean);
    return (
        <>
            {paragraphs.map((paragraph, index) => (
                <p key={`${index}:${paragraph.slice(0, 24)}`}>{renderInlineMarkdown(paragraph)}</p>
            ))}
        </>
    );
}

function renderInlineMarkdown(value: string): ReactNode[] {
    const nodes: ReactNode[] = [];
    const pattern = /(\*\*[^*]+\*\*|\*[^*]+\*)/g;
    let lastIndex = 0;
    let match: RegExpExecArray | null;
    while ((match = pattern.exec(value)) !== null) {
        if (match.index > lastIndex) {
            nodes.push(renderLineBreaks(value.slice(lastIndex, match.index), nodes.length));
        }
        const token = match[0];
        const text = token.startsWith("**") ? token.slice(2, -2) : token.slice(1, -1);
        nodes.push(
            token.startsWith("**") ? (
                <strong key={`strong-${match.index}`}>{text}</strong>
            ) : (
                <em key={`em-${match.index}`}>{text}</em>
            ),
        );
        lastIndex = match.index + token.length;
    }
    if (lastIndex < value.length) {
        nodes.push(renderLineBreaks(value.slice(lastIndex), nodes.length));
    }
    return nodes.flat();
}

function renderLineBreaks(value: string, keySeed: number): ReactNode[] {
    return value.split("\n").flatMap((line, index, lines) => {
        const nodes: ReactNode[] = [line];
        if (index < lines.length - 1) {
            nodes.push(<br key={`br-${keySeed}-${index}`} />);
        }
        return nodes;
    });
}
