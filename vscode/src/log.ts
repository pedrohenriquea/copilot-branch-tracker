import * as vscode from 'vscode';

/**
 * Canal "Copilot Tracker" no painel Output. O nível (trace/debug/info...) é
 * ajustado em "Developer: Set Log Level...". O token nunca é registrado.
 */
export const log = vscode.window.createOutputChannel('Copilot Tracker', { log: true });
