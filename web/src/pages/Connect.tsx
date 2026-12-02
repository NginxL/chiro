import { ConnectForm } from './Import.tsx'
import { FormPage, PageHeader } from '../ui.tsx'

/** Where the owner types the code a client CLI shows. */
export default function Connect() {
  return (
    <FormPage
      header={
        <PageHeader
          title="Connect a laptop"
          description={
            <>
              Type the code <code>chiro import … --server …</code> shows on a laptop, and it may import for 12 hours.
            </>
          }
          more={<p>It uploads a folder and proposes plans, nothing else. The same field is on the Import page.</p>}
        />
      }
    >
      <section className="panel">
        <ConnectForm />
      </section>
    </FormPage>
  )
}
