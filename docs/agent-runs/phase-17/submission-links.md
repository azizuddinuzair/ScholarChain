# Submission links (human-owned)

Student: Uzair Azizuddin (uaziz2@uic.edu). Repository: https://github.com/azizuddinuzair/ScholarChain (public).

- Demonstration video (unlisted YouTube): https://drive.google.com/file/d/1TCXzdr5-RWjFfEeAi4Ni_L7C5cwIH6wr/view?usp=sharing
- Final report: docs/report.md (canonical); identical copy reports/final-report.md
- Evaluation: docs/evaluation.md; raw outputs evaluation/raw/
- Archived evidence manifests: evidence/ (window 1 and window 2, 20261130T021338Z); verified local bulk copy kept by
  the student
- Deployed application: not available; torn down 2026-11-29 20:36 CST (inventory in docs/agent-runs/phase-14/human-gate.md)
- Resource inventory and cleanup: all resources destroyed 2026-11-29; bootstrap access key deleted

## Instructor-approved deviations (instructor's message, verbatim, Teams, 2026-11-19)

Hello
Azizuddin, Uzair:
My sincere apologies for missing your earlier messages. You did everything correctly, and I am very sorry for leaving you without a response, especially given your project schedule and AWS constraints.
Your proposed plan is approved, with a few clarifications.
S3 Vectors: The 10K-vector limit is approved.
EMR experiments: The 10K and 50K DBLP runs are approved. The additional 123K run is optional if your budget permits.
Single-node EMR: Acceptable if your vCPU quota increase is denied. Document the limitations regarding distributed execution and scalability.
S3 Vectors fallback: Exact vector search using embeddings stored in S3 is acceptable if AWS restrictions persist. Keep the native S3 Vectors implementation and document what was tested locally, in the AWS Emulator, and on actual AWS infrastructure.
Evaluation: Clearly document the actual experiments, resource restrictions, costs, and any deviations from the original requirements.
The $25 budget remains unchanged. Prioritize a working end-to-end AWS deployment over larger datasets or additional experiments. Please proceed with your plan. I appreciate your initiative in developing reasonable alternatives rather than letting AWS restrictions derail your progress.
Again, I sincerely apologize for overlooking your messages and any inconvenience this caused. Thank you for your patience and understanding.