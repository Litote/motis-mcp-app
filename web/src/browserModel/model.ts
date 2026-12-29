/**
 * The model in the browser: LFM2.5-350M of Liquid AI fine-tuned for the tools of this application (fine-tuning
 * repository of the project), its ONNX export on Hugging Face, at a fixed revision (the prompt profile it was trained
 * with: lite.ts BROWSER_PROFILE).
 */
export const BROWSER_MODEL_REPO = "Litote/LFM2.5-350M-motis-ONNX";
/** motis-lfm350m-tools9 (2026-12-29). */
export const BROWSER_MODEL_REVISION = "2710c23ddf5cf69c717a9e406b58a6c55150f164";
/** Its id in the model picker, apart from the models of OpenRouter. */
export const BROWSER_MODEL = "browser/LFM2.5-350M-motis";
/** Its name in the picker, after the title of the instance. */
export const BROWSER_MODEL_NAME = "LFM2.5 350M";
/** The day of its revision (YYYY-MM-DD), told in the picker: which one the browser runs. */
export const BROWSER_MODEL_DATE = "2026-12-29";
/** Size of the download, in MB (shown before it). */
export const BROWSER_MODEL_MB = 260;

export function isBrowserModel(model: string): boolean {
  return model === BROWSER_MODEL;
}
